package org.willcodes.bitbrains.core.drafts.impl

import com.intellij.openapi.diagnostic.Logger
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftKind
import org.willcodes.bitbrains.core.drafts.SetAsideReason
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.InstantSerializer
import org.willcodes.bitbrains.core.model.ReviewKey
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Instant

/** Log category of the drafts component. Never given draft text, tokens or headers. */
internal val DRAFTS_LOG: Logger = Logger.getInstance("bitbrains.drafts")

/** The version of the draft file format this plugin writes; a file of a higher version is never touched. */
internal const val DRAFT_FILE_FORMAT: Int = 1

/**
 * A publish that was started at [startedAt] and whose outcome is not known yet, with exactly what was sent: the
 * [kind], [text], [anchor] and the published comment it replied to or was attached to ([parentComment]). A later
 * look for the created item compares against this copy, never against the draft as it may be by then. [asTask] says the
 * comment is made a task once posted; with [postedComment] it was posted before, and only that is being sent.
 */
@Serializable
internal data class PublishMarker(
    val draft: DraftId,
    @Serializable(with = InstantSerializer::class) val startedAt: Instant,
    val kind: DraftKind,
    val text: String,
    val anchor: CommentAnchor? = null,
    val parentComment: Long? = null,
    val asTask: Boolean = false,
    val postedComment: Long? = null,
)

/** What a published draft leaves behind: its id, the item it became, and when, so links keep resolving. */
@Serializable
internal data class PublishedDraft(
    val draft: DraftId,
    val remote: EntityId,
    @Serializable(with = InstantSerializer::class) val publishedAt: Instant,
)

/**
 * What one draft file holds for one account and pull request: the unpublished drafts, the mappings of published
 * ones, and the publishes in flight.
 */
@Serializable
internal data class DraftFileContent(
    val formatVersion: Int,
    val key: ReviewKey,
    val drafts: List<Draft>,
    val published: List<PublishedDraft> = emptyList(),
    val publishing: List<PublishMarker> = emptyList(),
) {
    val isEmpty: Boolean get() = drafts.isEmpty() && published.isEmpty() && publishing.isEmpty()
}

/** The outcome of reading a draft file. */
internal sealed interface DraftFileRead {
    /** There is no file: no drafts yet. */
    data object Missing : DraftFileRead

    data class Read(val content: DraftFileContent, val bytes: Long) : DraftFileRead

    /** A newer plugin wrote the file; it must be kept as it is. */
    data object Newer : DraftFileRead

    /** The file exists but is not a valid draft file for its key. */
    data object Unreadable : DraftFileRead

    /** The file could not be read at all (permissions, a locked file); it must not be overwritten either. */
    data class Inaccessible(val error: IOException) : DraftFileRead
}

/** Whether this process may change a pull request's drafts. */
internal sealed interface DraftOwnership {
    /** This process owns them until [release]. */
    class Owned(private val channel: FileChannel, private val lock: FileLock) : DraftOwnership {
        fun release() {
            try {
                if (lock.isValid) lock.release()
                channel.close()
            } catch (e: IOException) {
                DRAFTS_LOG.debug("A draft owner lock could not be released: ${e.javaClass.simpleName}")
            }
        }
    }

    /** Another IDE process (or another store in this one) owns them. */
    data object Elsewhere : DraftOwnership

    /** The folder does not support locking, or cannot be written; nobody may change them here. */
    data class Unsupported(val error: IOException) : DraftOwnership
}

/**
 * Draft files under [root]: one JSON file per account and pull request, at
 * `a-<account>/w-<workspace>/r-<slug>/pr-<number>.json`. Each segment is encoded so that it is safe and distinct on
 * case-insensitive file systems, can never be a reserved device name, and stays short.
 *
 * - One process at a time owns a pull request's file: it holds an operating-system lock on `pr-<number>.owner`
 *   next to it ([own]), and only the owner writes the file or clears leftovers. Every IDE process using the same
 *   folder shares it, so this is what keeps two of them from acting on the same drafts.
 * - Writes are atomic: the content goes to a temporary file next to the target, is forced to disk, and then
 *   replaces the target in one move, so a crash leaves either the old or the new file, never a mix. A replace the
 *   file system refuses for a moment is tried again briefly. [beforeReplace] runs before each attempt to replace;
 *   it exists so that an interrupted or refused write can be reproduced.
 * - A file that cannot be used is moved aside under `<name>.newer-<time>` or `<name>.unreadable-<time>`, never
 *   replacing anything, and at most [MAX_SET_ASIDE] per pull request; [setAsideFiles] finds them again.
 */
internal class DraftFiles(val root: Path, private val beforeReplace: (Path) -> Unit = {}) {
    /** The file of [key]'s drafts. */
    fun pathOf(key: ReviewKey): Path =
        root.resolve("a-" + encodeSegment(key.account.value))
            .resolve("w-" + encodeSegment(key.repo.workspace))
            .resolve("r-" + encodeSegment(key.repo.slug))
            .resolve("pr-${key.pr.number}$EXTENSION")

    /** Tries to become the owner of [key]'s drafts, without waiting. */
    fun own(key: ReviewKey): DraftOwnership = ownFile(pathOf(key))

    /** The lock file next to the draft file at [path]. */
    fun ownerOf(path: Path): Path = path.resolveSibling(path.fileName.toString().removeSuffix(EXTENSION) + OWNER)

    /** Tries to become the owner of the draft file at [path] (one of [pathOf]), without waiting. */
    fun ownFile(path: Path): DraftOwnership {
        val channel = try {
            Files.createDirectories(path.parent)
            FileChannel.open(ownerOf(path), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        } catch (e: IOException) {
            return DraftOwnership.Unsupported(e)
        }
        val lock = try {
            channel.tryLock()
        } catch (e: OverlappingFileLockException) {
            null
        } catch (e: IOException) {
            closeQuietly(channel)
            return DraftOwnership.Unsupported(e)
        }
        if (lock == null) {
            closeQuietly(channel)
            return DraftOwnership.Elsewhere
        }
        return DraftOwnership.Owned(channel, lock)
    }

    private fun closeQuietly(channel: FileChannel) {
        try {
            channel.close()
        } catch (e: IOException) {
            DRAFTS_LOG.debug("A draft owner file could not be closed: ${e.javaClass.simpleName}")
        }
    }

    /** Reads [key]'s file; as its [owner], also deletes a temporary file an interrupted write left behind. */
    fun read(key: ReviewKey, owner: Boolean = true): DraftFileRead {
        val path = pathOf(key)
        if (owner) deleteQuietly(temporaryOf(path))
        val bytes = try {
            Files.readAllBytes(path)
        } catch (e: NoSuchFileException) {
            return DraftFileRead.Missing
        } catch (e: IOException) {
            return DraftFileRead.Inaccessible(e)
        }
        return decode(bytes, key)
    }

    /**
     * Writes [content] to [key]'s file atomically, or deletes the file when nothing is left to keep; returns the
     * size written. Only the owner writes. Throws [IOException] when the disk refuses.
     */
    fun write(key: ReviewKey, content: DraftFileContent): Long {
        val path = pathOf(key)
        if (content.isEmpty) {
            Files.deleteIfExists(path)
            return 0
        }
        val bytes = JSON.encodeToString(DraftFileContent.serializer(), content).toByteArray(Charsets.UTF_8)
        writeBytes(path, bytes)
        return bytes.size.toLong()
    }

    /**
     * Writes [bytes] to the draft file at [path] (one of [pathOf]) atomically, as [write] does. Only the owner of
     * that file writes it. Throws [IOException] when the disk refuses.
     */
    fun writeBytes(path: Path, bytes: ByteArray) {
        Files.createDirectories(path.parent)
        val temporary = temporaryOf(path)
        FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use { channel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
        replace(temporary, path)
    }

    /** Deletes the temporary file an interrupted write of the draft file at [path] left behind; for its owner only. */
    fun deleteTemporary(path: Path) = deleteQuietly(temporaryOf(path))

    /** True when [file] is a file moved aside by [setAside], whatever its pull request. */
    fun isSetAsideFile(file: Path): Boolean {
        val name = file.fileName.toString()
        return listOf(NEWER, UNREADABLE, EARLIER).any { name.contains("$EXTENSION.$it-") }
    }

    /** Where a move from another folder stages the copy of the draft file at [path] before it takes its place. */
    fun stagingOf(path: Path): Path = path.resolveSibling("${path.fileName}$STAGING")

    /** The draft file whose staged copy is [staging] ([stagingOf]), or null when [staging] is not one. */
    fun draftOfStaging(staging: Path): Path? {
        val name = staging.fileName.toString()
        return if (name.endsWith("$EXTENSION$STAGING")) staging.resolveSibling(name.removeSuffix(STAGING)) else null
    }

    /** The draft files under [root] that have a staged copy ([stagingOf]) waiting to take their place. */
    fun listStaged(): List<Path> {
        if (!Files.isDirectory(root)) return emptyList()
        return Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it) }.toList().mapNotNull { draftOfStaging(it) }
        }
    }

    /** The draft file whose lock file is [owner], or null when [owner] is not a lock file. */
    fun draftOfOwner(owner: Path): Path? {
        val name = owner.fileName.toString()
        return if (name.endsWith(OWNER)) owner.resolveSibling(name.removeSuffix(OWNER) + EXTENSION) else null
    }

    /** The draft file whose temporary file is [temporary], or null when [temporary] is not one. */
    fun draftOfTemporary(temporary: Path): Path? {
        val name = temporary.fileName.toString()
        return if (name.endsWith("$EXTENSION$TEMPORARY")) temporary.resolveSibling(name.removeSuffix(TEMPORARY)) else null
    }

    /**
     * Moves [temporary] over [path]. Windows refuses to replace a file for a moment while another process reads it
     * or just after it was written; such a refusal is tried again a few times, [REPLACE_PAUSES_MILLIS] apart, before
     * it is thrown. Any other failure is thrown at once.
     */
    private fun replace(temporary: Path, path: Path) {
        var attempt = 0
        while (true) {
            try {
                beforeReplace(path)
                try {
                    Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (e: AtomicMoveNotSupportedException) {
                    Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
                }
                return
            } catch (e: FileSystemException) {
                if (!isMomentaryRefusal(e) || attempt >= REPLACE_PAUSES_MILLIS.size) throw e
                pause(REPLACE_PAUSES_MILLIS[attempt++])
            }
        }
    }

    /** Access denied, or (on Windows) a sharing violation, which file systems report without a subclass. */
    private fun isMomentaryRefusal(e: FileSystemException): Boolean = e is AccessDeniedException || e.javaClass == FileSystemException::class.java

    private fun pause(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
    /**
     * Moves [key]'s file aside under a new name next to it, never replacing another file; returns where it went,
     * or null when it could not be moved or [MAX_SET_ASIDE] files are set aside already.
     */
    fun setAside(key: ReviewKey, reason: SetAsideReason, now: Instant): Path? = setAsideAt(pathOf(key), pathOf(key), reason, now)

    /**
     * Moves the file [source] aside next to the draft file at [path] (one of [pathOf]), under a new name, never
     * replacing another file; returns where it went, or null when it could not be moved or [MAX_SET_ASIDE] files are
     * set aside there already. [source] may be [path] itself or a file in another folder.
     */
    fun setAsideAt(source: Path, path: Path, reason: SetAsideReason, now: Instant): Path? {
        if (setAsideFilesOf(path).size >= MAX_SET_ASIDE) return null
        val label = when (reason) {
            SetAsideReason.NEWER_FORMAT -> NEWER
            SetAsideReason.EARLIER_COPY -> EARLIER
            else -> UNREADABLE
        }
        for (attempt in 0 until MAX_NAME_ATTEMPTS) {
            val suffix = if (attempt == 0) "" else "-$attempt"
            val target = path.resolveSibling("${path.fileName}.$label-${now.toEpochMilli()}$suffix")
            try {
                Files.createDirectories(target.parent)
                return Files.move(source, target)
            } catch (e: FileAlreadyExistsException) {
                continue
            } catch (e: IOException) {
                DRAFTS_LOG.warn("A draft file could not be moved aside: ${e.javaClass.simpleName}")
                return null
            }
        }
        return null
    }

    /** The files of [key] moved aside so far, by this or an earlier run, with why. */
    fun setAsideFiles(key: ReviewKey): List<Pair<Path, SetAsideReason>> = setAsideFilesOf(pathOf(key))

    /** The files moved aside next to the draft file at [path], with why. */
    fun setAsideFilesOf(path: Path): List<Pair<Path, SetAsideReason>> {
        val folder = path.parent
        if (!Files.isDirectory(folder)) return emptyList()
        val prefix = "${path.fileName}."
        return try {
            Files.list(folder).use { files ->
                files.toList().mapNotNull { file ->
                    val name = file.fileName.toString()
                    when {
                        !name.startsWith(prefix) -> null
                        name.startsWith("$prefix$NEWER-") -> file to SetAsideReason.NEWER_FORMAT
                        name.startsWith("$prefix$UNREADABLE-") -> file to SetAsideReason.UNREADABLE
                        name.startsWith("$prefix$EARLIER-") -> file to SetAsideReason.EARLIER_COPY
                        else -> null
                    }
                }.sortedBy { it.first.fileName.toString() }
            }
        } catch (e: IOException) {
            emptyList()
        }
    }

    /** Reads [path], a file set aside next to [key]'s draft file ([setAsideFiles]); anything else is [DraftFileRead.Missing]. */
    fun readSetAside(key: ReviewKey, path: Path): DraftFileRead {
        if (setAsideFiles(key).none { it.first == path }) return DraftFileRead.Missing
        val bytes = try {
            Files.readAllBytes(path)
        } catch (e: NoSuchFileException) {
            return DraftFileRead.Missing
        } catch (e: IOException) {
            return DraftFileRead.Inaccessible(e)
        }
        return decode(bytes, key)
    }

    /** Deletes [path], a file set aside next to [key]'s draft file ([setAsideFiles]); true when it is gone. */
    fun deleteSetAside(key: ReviewKey, path: Path): Boolean {
        if (setAsideFiles(key).none { it.first == path }) return !Files.exists(path) && path.parent == pathOf(key).parent
        return try {
            Files.deleteIfExists(path)
            true
        } catch (e: IOException) {
            DRAFTS_LOG.warn("A set-aside draft file could not be deleted: ${e.javaClass.simpleName}")
            false
        }
    }

    /** Every draft file under [root], for totals across accounts and pull requests. */
    fun listAll(): List<Path> {
        if (!Files.isDirectory(root)) return emptyList()
        return Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(EXTENSION) }.toList()
        }
    }

    /** The number of unpublished drafts in the file at [path], or zero when it cannot be read. */
    fun unpublishedCount(path: Path): Int = try {
        JSON.decodeFromString(DraftFileContent.serializer(), Files.readString(path)).drafts.size
    } catch (e: IOException) {
        0
    } catch (e: SerializationException) {
        0
    } catch (e: IllegalArgumentException) {
        0
    }

    private fun decode(bytes: ByteArray, key: ReviewKey): DraftFileRead {
        val text = String(bytes, Charsets.UTF_8)
        return try {
            val tree = JSON.parseToJsonElement(text) as? JsonObject ?: return DraftFileRead.Unreadable
            if (isNewer(tree)) return DraftFileRead.Newer
            val content = JSON.decodeFromJsonElement(DraftFileContent.serializer(), tree)
            if (isConsistent(content, key)) DraftFileRead.Read(content, bytes.size.toLong()) else DraftFileRead.Unreadable
        } catch (e: SerializationException) {
            DraftFileRead.Unreadable
        } catch (e: IllegalArgumentException) {
            DraftFileRead.Unreadable
        }
    }

    /** True when the file, or any draft in it, says it was written in a format newer than this plugin's. */
    private fun isNewer(tree: JsonObject): Boolean {
        val fileVersion = (tree["formatVersion"] as? JsonPrimitive)?.intOrNull
        if (fileVersion != null && fileVersion > DRAFT_FILE_FORMAT) return true
        val drafts = tree["drafts"] as? JsonArray ?: return false
        return drafts.any { draft ->
            val fields = draft as? JsonObject ?: return@any false
            val version = (fields["formatVersion"] as? JsonPrimitive)?.intOrNull
            // Only a marked draft is ever written in the format of one here; any other in it comes from a newer plugin.
            version != null && version > Draft.formatOf((fields["asTask"] as? JsonPrimitive)?.booleanOrNull == true)
        }
    }

    private fun isConsistent(content: DraftFileContent, key: ReviewKey): Boolean {
        val ids = content.drafts.map { it.id } + content.published.map { it.draft }
        return content.formatVersion >= 1 &&
            content.key == key &&
            content.drafts.all { it.key == key && !it.isPublished } &&
            content.published.all { it.remote.pr == key.pr } &&
            ids.toSet().size == ids.size
    }

    private fun temporaryOf(path: Path): Path = path.resolveSibling("${path.fileName}$TEMPORARY")

    private fun deleteQuietly(path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (e: IOException) {
            DRAFTS_LOG.debug("A leftover temporary draft file could not be deleted: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        private const val EXTENSION = ".json"
        private const val TEMPORARY = ".tmp"
        private const val OWNER = ".owner"
        private const val NEWER = "newer"
        private const val UNREADABLE = "unreadable"
        private const val EARLIER = "earlier"
        private const val STAGING = ".moving"
        private const val MAX_NAME_ATTEMPTS = 100

        /** How many unusable files are kept aside per pull request; beyond that the file is left in place. */
        const val MAX_SET_ASIDE: Int = 5

        /** Encoded segments longer than this are shortened and made unique with a hash. */
        private const val MAX_SEGMENT = 80

        /** The pauses before each further attempt at a replace refused for a moment; 70 ms at most in all. */
        val REPLACE_PAUSES_MILLIS: List<Long> = listOf(10L, 20L, 40L)

        /**
         * Strict: a file with fields this version does not know is set aside rather than rewritten without them.
         * This relies on every change to the stored fields raising [DRAFT_FILE_FORMAT] (or [Draft.CURRENT_FORMAT]).
         */
        val JSON: Json = Json {
            ignoreUnknownKeys = false
            encodeDefaults = false
        }

        /**
         * Encodes a path segment: lower-case letters, digits, `_` and `-` stay; every other byte of its UTF-8 form
         * becomes `~` and two hex digits, so dots, upper case and anything else cannot clash or escape the folder.
         * A long result is cut and given a hash of the whole text. Callers add a fixed prefix, so no segment can be
         * a reserved device name such as `con` or `nul`.
         */
        fun encodeSegment(text: String): String {
            val encoded = buildString {
                for (byte in text.toByteArray(Charsets.UTF_8)) {
                    val value = byte.toInt() and 0xff
                    val c = value.toChar()
                    if (c in 'a'..'z' || c in '0'..'9' || c == '_' || c == '-') append(c) else append('~').append("%02x".format(value))
                }
            }
            if (encoded.length <= MAX_SEGMENT) return encoded
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            return encoded.take(MAX_SEGMENT - 18) + "~h" + digest.take(8).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }
}
