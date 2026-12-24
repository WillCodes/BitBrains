package org.willcodes.bitbrains.core.drafts.impl

import org.willcodes.bitbrains.core.drafts.SetAsideReason
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Instant

/**
 * Moves drafts from the folder earlier versions of the plugin kept them in ([from]) into the current one ([to]),
 * once per pull request, never overwriting and never losing a draft. Both folders lay files out the same way, so a
 * file keeps its path relative to its folder.
 *
 * - A pull request's file is moved only while this process owns it in both folders (see [DraftFiles.own]): an IDE
 *   still running an earlier version keeps the drafts it has open where they are, and they are moved another time.
 * - Exactly one copy can be loaded at any moment. The file is first copied byte for byte, with an atomic write, to a
 *   staging file next to its new place ([DraftFiles.stagingOf]), read back and compared; then the old file is
 *   deleted; then the staging file is renamed into place, never replacing a file. A failure before the old file is
 *   gone removes the staging file and leaves the old one; a staging file found at the next move is finished (old
 *   file gone) or dropped and the move done again (old file still there). Warnings never carry file content.
 * - When [to] already has a file for that pull request: an identical old copy is deleted (or, when it cannot be,
 *   the new copy is, so the old one stays the only one); a different one is moved next to the new file as an
 *   earlier copy ([SetAsideReason.EARLIER_COPY]), so it is reported and not lost. Only when even that cannot be done
 *   does it stay where it is.
 * - Files set aside as unusable are moved along under the same name, unless that name is taken in [to].
 * - Lock files and temporary files left in [from] with no draft file beside them are deleted while their lock is
 *   held (a lock file that cannot be deleted then is left), and folders left empty are removed, up to and including
 *   [removableTop], never above it.
 *
 * [beforeDeleteEarlier] runs before an old draft file is deleted; it exists so that a refused delete can be
 * reproduced. Not thread-safe: callers run one move at a time.
 */
internal class DraftFolderMove(
    private val from: DraftFiles,
    private val to: DraftFiles,
    private val removableTop: Path,
    private val clock: () -> Instant = Instant::now,
    private val beforeDeleteEarlier: (Path) -> Unit = {},
) {
    /** What [move] did with one pull request's old file. */
    enum class Outcome {
        /** There was no old file. */
        NONE,

        /** The drafts are now in the new folder only. */
        MOVED,

        /** The new folder had different drafts for the pull request; the old file is kept next to them as an earlier copy. */
        KEPT_AS_EARLIER_COPY,

        /** The old file could not be moved now (open elsewhere, or a failure); it is where it was and the only copy. */
        LEFT,
    }

    /**
     * The paths in [to] of every old draft file still in [from], and of every staged copy in [to] an interrupted move
     * left (its old file may be gone already, so only finishing the move puts those drafts back in use).
     */
    fun pending(): List<Path> = try {
        (from.listAll().map { targetOf(it) } + to.listStaged()).distinct()
    } catch (e: IOException) {
        DRAFTS_LOG.warn("The earlier drafts folder could not be listed: ${e.javaClass.simpleName}")
        emptyList()
    } catch (e: UncheckedIOException) {
        DRAFTS_LOG.warn("The earlier drafts folder could not be listed: ${e.cause?.javaClass?.simpleName}")
        emptyList()
    }

    /** Moves the old file of the draft file at [target] (a path in [to]) and the files set aside with it. */
    fun move(target: Path): Outcome {
        val source = from.root.resolve(to.root.relativize(target))
        val outcome = if (Files.exists(source) || Files.exists(to.stagingOf(target))) moveLocked(source, target) else Outcome.NONE
        moveSetAside(source)
        removeEmptyFrom(source.parent)
        return outcome
    }

    /** Moves set-aside files no pull request took along, drops leftover lock files, then removes empty folders. */
    fun finish() {
        if (!Files.isDirectory(from.root)) {
            removeEmptyFrom(from.root.parent)
            return
        }
        try {
            val files = Files.walk(from.root).use { paths -> paths.filter { Files.isRegularFile(it) }.toList() }
            files.filter { from.isSetAsideFile(it) }.forEach { moveAlong(it) }
            files.mapNotNull { from.draftOfOwner(it) ?: from.draftOfTemporary(it) }.distinct().forEach { dropLeftovers(it) }
            val folders = Files.walk(from.root).use { paths -> paths.filter { Files.isDirectory(it) }.toList() }
            folders.sortedByDescending { it.nameCount }.forEach { deleteIfEmpty(it) }
        } catch (e: IOException) {
            DRAFTS_LOG.warn("The earlier drafts folder could not be tidied: ${e.javaClass.simpleName}")
        } catch (e: UncheckedIOException) {
            DRAFTS_LOG.warn("The earlier drafts folder could not be tidied: ${e.cause?.javaClass?.simpleName}")
        }
        removeEmptyFrom(from.root)
    }

    private fun targetOf(source: Path): Path = to.root.resolve(from.root.relativize(source))

    /** Takes [path]'s lock in [folder], or logs why not and returns null. */
    private fun ownOrLog(folder: DraftFiles, path: Path, elsewhere: String): DraftOwnership.Owned? =
        when (val ownership = folder.ownFile(path)) {
            is DraftOwnership.Owned -> ownership
            is DraftOwnership.Elsewhere -> {
                DRAFTS_LOG.info(elsewhere)
                null
            }
            is DraftOwnership.Unsupported -> {
                DRAFTS_LOG.warn("Earlier drafts are not moved now: their folder cannot be locked: ${ownership.error.javaClass.simpleName}")
                null
            }
        }

    private fun moveLocked(source: Path, target: Path): Outcome {
        val newOwner = ownOrLog(to, target, "Earlier drafts are not moved now: their new place is open elsewhere") ?: return Outcome.LEFT
        try {
            val oldOwner = ownOrLog(from, source, "Earlier drafts are not moved now: they are open in an IDE running an earlier version")
                ?: return Outcome.LEFT
            return try {
                (recoverStaging(source, target) ?: copyThenDelete(source, target)).also {
                    // Deleted while its lock is held, so no other process can take it meanwhile; left when that fails.
                    if (!Files.exists(source)) deleteQuietly(from.ownerOf(source))
                }
            } finally {
                oldOwner.release()
            }
        } finally {
            newOwner.release()
        }
    }

    /**
     * Deals with a staging file an interrupted move left; call while owning both files. Returns the outcome when the
     * move is over, or null when it is to be done (again) from the old file.
     */
    private fun recoverStaging(source: Path, target: Path): Outcome? {
        val staging = to.stagingOf(target)
        to.deleteTemporary(staging)
        if (!Files.exists(staging)) return null
        if (Files.exists(source)) {
            // The old file was not deleted, so it is still the only copy: drop the staging one and move again.
            return if (deleteQuietly(staging)) null else Outcome.LEFT
        }
        if (!Files.exists(target)) return if (commitStaging(staging, target)) Outcome.MOVED else Outcome.LEFT
        // Cannot happen while the move holds both locks; kept rather than lost.
        return if (to.setAsideAt(staging, target, SetAsideReason.EARLIER_COPY, clock()) != null) Outcome.KEPT_AS_EARLIER_COPY else Outcome.LEFT
    }

    /** Call while owning both files. */
    private fun copyThenDelete(source: Path, target: Path): Outcome {
        from.deleteTemporary(source)
        val bytes = try {
            Files.readAllBytes(source)
        } catch (e: NoSuchFileException) {
            return Outcome.NONE
        } catch (e: IOException) {
            DRAFTS_LOG.warn("Earlier drafts could not be read; they are left where they are: ${e.javaClass.simpleName}")
            return Outcome.LEFT
        }
        val existing = try {
            Files.readAllBytes(target)
        } catch (e: NoSuchFileException) {
            null
        } catch (e: IOException) {
            DRAFTS_LOG.warn("Drafts could not be read; earlier drafts are left where they are: ${e.javaClass.simpleName}")
            return Outcome.LEFT
        }
        if (existing != null) return keepExisting(source, target, existing, bytes)

        val staging = to.stagingOf(target)
        try {
            to.writeBytes(staging, bytes)
            if (!Files.readAllBytes(staging).contentEquals(bytes)) throw IOException("The copied draft file differs from the original")
        } catch (e: IOException) {
            DRAFTS_LOG.warn("Earlier drafts could not be copied; they are left where they are: ${e.javaClass.simpleName}")
            deleteQuietly(staging)
            to.deleteTemporary(staging)
            return Outcome.LEFT
        }
        if (!deleteOld(source)) {
            deleteQuietly(staging)
            return Outcome.LEFT
        }
        // The old file is gone: from here the staging file is the only copy, finished now or at the next move.
        return if (commitStaging(staging, target)) Outcome.MOVED else Outcome.LEFT
    }

    /** The new folder has drafts for the pull request already; call while owning both files. */
    private fun keepExisting(source: Path, target: Path, existing: ByteArray, bytes: ByteArray): Outcome {
        if (existing.contentEquals(bytes)) {
            if (deleteOld(source)) return Outcome.MOVED
            // The old file stays, so the new identical copy goes: never two copies that can both be used.
            if (!deleteQuietly(target)) DRAFTS_LOG.warn("An identical copy of earlier drafts could not be removed; both stay until a later start")
            return Outcome.LEFT
        }
        if (to.setAsideAt(source, target, SetAsideReason.EARLIER_COPY, clock()) != null) {
            DRAFTS_LOG.warn("Drafts of a pull request existed in both the earlier and the current folder; the earlier copy is kept aside")
            return Outcome.KEPT_AS_EARLIER_COPY
        }
        DRAFTS_LOG.warn("Drafts of a pull request exist in both the earlier and the current folder; the earlier copy stays where it is")
        return Outcome.LEFT
    }

    /** Renames [staging] into place at [target], never replacing a file; false when it is to be finished later. */
    private fun commitStaging(staging: Path, target: Path): Boolean = try {
        // A rename within one folder; without options it never replaces a file.
        Files.move(staging, target)
        true
    } catch (e: FileAlreadyExistsException) {
        DRAFTS_LOG.warn("Moved drafts could not take their place: it is taken; they are kept aside")
        to.setAsideAt(staging, target, SetAsideReason.EARLIER_COPY, clock())
        false
    } catch (e: IOException) {
        DRAFTS_LOG.warn("Moved drafts could not take their place yet; this is finished at a later start: ${e.javaClass.simpleName}")
        false
    }

    private fun deleteOld(source: Path): Boolean = try {
        beforeDeleteEarlier(source)
        Files.deleteIfExists(source)
        true
    } catch (e: IOException) {
        DRAFTS_LOG.warn("An earlier draft file could not be deleted; it is left where it is: ${e.javaClass.simpleName}")
        false
    }

    /** Deletes the lock and temporary files of the draft file at [source] when it is gone and nothing holds its lock. */
    private fun dropLeftovers(source: Path) {
        if (Files.exists(source)) return
        val owner = from.ownFile(source) as? DraftOwnership.Owned ?: return
        try {
            from.deleteTemporary(source)
            // Deleted while its lock is held, so no other process can take it meanwhile; left when that fails.
            if (!Files.exists(source)) deleteQuietly(from.ownerOf(source))
        } finally {
            owner.release()
        }
    }

    private fun moveSetAside(source: Path) {
        val folder = source.parent
        if (!Files.isDirectory(folder)) return
        val prefix = "${source.fileName}."
        try {
            Files.list(folder).use { files -> files.toList() }
                .filter { it.fileName.toString().startsWith(prefix) && from.isSetAsideFile(it) }
                .forEach { moveAlong(it) }
        } catch (e: IOException) {
            DRAFTS_LOG.warn("Earlier set-aside draft files could not be listed: ${e.javaClass.simpleName}")
        } catch (e: UncheckedIOException) {
            DRAFTS_LOG.warn("Earlier set-aside draft files could not be listed: ${e.cause?.javaClass?.simpleName}")
        }
    }

    private fun moveAlong(file: Path) {
        val target = targetOf(file)
        try {
            Files.createDirectories(target.parent)
            Files.move(file, target)
        } catch (e: FileAlreadyExistsException) {
            DRAFTS_LOG.warn("An earlier set-aside draft file is kept where it is: its name is taken")
        } catch (e: IOException) {
            DRAFTS_LOG.warn("An earlier set-aside draft file could not be moved; it is kept where it is: ${e.javaClass.simpleName}")
        }
    }

    /** Removes [start] and each folder above it while empty, up to [removableTop]. */
    private fun removeEmptyFrom(start: Path?) {
        var folder = start
        while (folder != null && folder.startsWith(removableTop)) {
            if (!deleteIfEmpty(folder)) return
            if (folder == removableTop) return
            folder = folder.parent
        }
    }

    /** Deletes [folder] when it is an empty folder; true when it is gone. */
    private fun deleteIfEmpty(folder: Path): Boolean {
        if (!folder.startsWith(removableTop)) return false
        return try {
            if (Files.exists(folder) && !Files.isDirectory(folder)) return false
            Files.deleteIfExists(folder)
            true
        } catch (e: DirectoryNotEmptyException) {
            false
        } catch (e: IOException) {
            false
        }
    }

    /** Deletes [path] if it is there; false when it is still there. */
    private fun deleteQuietly(path: Path): Boolean = try {
        Files.deleteIfExists(path)
        true
    } catch (e: IOException) {
        DRAFTS_LOG.debug("A leftover draft file could not be deleted: ${e.javaClass.simpleName}")
        false
    }
}
