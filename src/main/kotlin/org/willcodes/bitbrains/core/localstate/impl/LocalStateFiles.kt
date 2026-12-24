package org.willcodes.bitbrains.core.localstate.impl

import com.intellij.openapi.diagnostic.Logger
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.willcodes.bitbrains.core.model.AccountId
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

/** Log category of the local state component. Never given paths of files under review, tokens or comment text. */
internal val LOCAL_STATE_LOG: Logger = Logger.getInstance("bitbrains.localstate")

/**
 * The versions of the local state file format and how an older file is brought up to the [current] one: [steps]
 * maps a version to the change that turns a file of that version into the next. A file of a version above [current]
 * was written by a newer plugin and is never read or changed.
 */
internal class LocalStateFormat(val current: Int = CURRENT, private val steps: Map<Int, (JsonObject) -> JsonObject> = STEPS) {
    /** What reading a file's JSON tree gives: the tree in the current format, or why it cannot be used. */
    sealed interface Upgrade {
        data class Current(val tree: JsonObject) : Upgrade

        data object Newer : Upgrade

        data object Unreadable : Upgrade
    }

    /** Brings [tree] to the [current] format, one step at a time. */
    fun upgrade(tree: JsonObject): Upgrade {
        var version = (tree[VERSION_FIELD] as? JsonPrimitive)?.intOrNull ?: return Upgrade.Unreadable
        if (version > current) return Upgrade.Newer
        if (version < 1) return Upgrade.Unreadable
        var upgraded = tree
        while (version < current) {
            val step = steps[version] ?: return Upgrade.Unreadable
            upgraded = try {
                step(upgraded)
            } catch (e: IllegalArgumentException) {
                return Upgrade.Unreadable
            }
            version++
            if ((upgraded[VERSION_FIELD] as? JsonPrimitive)?.intOrNull != version) return Upgrade.Unreadable
        }
        return Upgrade.Current(upgraded)
    }

    companion object {
        const val VERSION_FIELD: String = "formatVersion"

        /** The format this plugin writes. Raised, with a step from the version before, whenever the stored fields change. */
        const val CURRENT: Int = 1

        /** No earlier format exists yet; a step from version 1 is added here when version 2 comes. */
        val STEPS: Map<Int, (JsonObject) -> JsonObject> = emptyMap()
    }
}

/** How one kind of state file is written and checked: its serializer and the check that a file is sound for its name. */
internal class FileKind<T>(val serializer: KSerializer<T>, val isSound: (T) -> Boolean)

/** The outcome of reading a state file. */
internal sealed interface FileRead<out T> {
    /** There is no file. */
    data object Missing : FileRead<Nothing>

    data class Read<T>(val value: T) : FileRead<T>

    /** The file could not be used and was moved aside; start afresh. */
    data object SetAside : FileRead<Nothing>

    /** The file could not be read, or not moved aside, and must not be overwritten: keep changes in memory only. */
    data object Blocked : FileRead<Nothing>
}

/**
 * Local state files under [root]:
 * - `a-<account>/seen.json`: the account's seen marks;
 * - `a-<account>/w-<workspace>/r-<slug>/pr-<number>.json`: a pull request's viewed files and last review;
 * - `a-<account>.lock`: the lock every change of the account's files holds, so two IDE processes, or two stores in
 *   one, never interleave a read and a write.
 *
 * Each segment is encoded so that it is safe and distinct on case-insensitive file systems. Writes are atomic: the
 * content goes to a temporary file that then replaces the target in one move. A file that cannot be used (not JSON,
 * not sound, or of a newer format) is moved aside as `<name>.unreadable-<time>` or `<name>.newer-<time>`, at most
 * [MAX_SET_ASIDE] per file; past that an unreadable file is deleted and a newer plugin's file is left untouched.
 */
internal class LocalStateFiles(val root: Path, private val format: LocalStateFormat = LocalStateFormat(), private val now: () -> Instant = Instant::now) {
    /** Files of a newer plugin left in place because enough copies are aside already; they are not written. */
    private val newerKept: MutableSet<Path> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** True when the last read of [path] found a newer plugin's file and left it in place. */
    fun isNewerKept(path: Path): Boolean = path in newerKept

    fun accountFolder(account: AccountId): Path = root.resolve(accountFolderName(account))

    fun seenFile(account: AccountId): Path = accountFolder(account).resolve("seen$EXTENSION")

    fun pullRequestFile(key: ReviewKey): Path = accountFolder(key.account)
        .resolve("w-" + encodeSegment(key.repo.workspace))
        .resolve("r-" + encodeSegment(key.repo.slug))
        .resolve("pr-${key.pr.number}$EXTENSION")

    /**
     * Runs [block] holding [account]'s lock, waiting up to [LOCK_WAIT_MILLIS] for another holder to finish; returns
     * null without running it when the lock cannot be had.
     */
    fun <R> withLock(account: AccountId, block: () -> R): R? = withFolderLock(accountFolderName(account), block)

    /** Runs [block] holding the lock of the account folder named [folderName], as [withLock] does. */
    fun <R> withFolderLock(folderName: String, block: () -> R): R? {
        val channel = try {
            Files.createDirectories(root)
            FileChannel.open(root.resolve(folderName + LOCK), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        } catch (e: IOException) {
            LOCAL_STATE_LOG.warn("The local state lock could not be opened: ${e.javaClass.simpleName}")
            return null
        }
        channel.use {
            val lock = acquire(channel) ?: return null
            try {
                return block()
            } finally {
                try {
                    if (lock.isValid) lock.release()
                } catch (e: IOException) {
                    LOCAL_STATE_LOG.debug("The local state lock could not be released: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    /** Tries the lock until it is free; another store of this process holding it shows as an overlapping lock. */
    private fun acquire(channel: FileChannel): FileLock? {
        val deadline = System.nanoTime() + LOCK_WAIT_MILLIS * 1_000_000
        while (true) {
            try {
                channel.tryLock()?.let { return it }
            } catch (e: OverlappingFileLockException) {
                // Held by another channel of this process; wait as for another process.
            } catch (e: IOException) {
                LOCAL_STATE_LOG.warn("The local state lock is not supported here: ${e.javaClass.simpleName}")
                return null
            }
            if (System.nanoTime() > deadline) {
                LOCAL_STATE_LOG.warn("The local state lock was not released in time")
                return null
            }
            pause(LOCK_PAUSE_MILLIS)
        }
    }

    /** Reads the file at [path] as [kind]; a file that cannot be used is moved aside. */
    fun <T> read(path: Path, kind: FileKind<T>): FileRead<T> {
        val bytes = try {
            Files.readAllBytes(path)
        } catch (e: NoSuchFileException) {
            newerKept.remove(path)
            return FileRead.Missing
        } catch (e: IOException) {
            LOCAL_STATE_LOG.warn("A local state file could not be read: ${e.javaClass.simpleName}")
            return FileRead.Blocked
        }
        val (label, value) = decode(bytes, kind)
        if (label != NEWER) newerKept.remove(path)
        if (value != null) return FileRead.Read(value)
        return if (setAside(path, label)) FileRead.SetAside else FileRead.Blocked
    }

    private fun <T> decode(bytes: ByteArray, kind: FileKind<T>): Pair<String, T?> = try {
        val tree = JSON.parseToJsonElement(String(bytes, Charsets.UTF_8)) as? JsonObject
        when (val upgraded = tree?.let(format::upgrade) ?: LocalStateFormat.Upgrade.Unreadable) {
            LocalStateFormat.Upgrade.Newer -> NEWER to null
            LocalStateFormat.Upgrade.Unreadable -> UNREADABLE to null
            is LocalStateFormat.Upgrade.Current -> {
                val value = JSON.decodeFromJsonElement(kind.serializer, upgraded.tree)
                if (kind.isSound(value)) UNREADABLE to value else UNREADABLE to null
            }
        }
    } catch (e: SerializationException) {
        UNREADABLE to null
    } catch (e: IllegalArgumentException) {
        UNREADABLE to null
    }

    /** Writes [value] to [path] atomically. Throws [IOException] when the disk refuses. */
    fun <T> write(path: Path, kind: FileKind<T>, value: T) {
        val bytes = JSON.encodeToString(kind.serializer, value).toByteArray(Charsets.UTF_8)
        Files.createDirectories(path.parent)
        val temporary = path.resolveSibling("${path.fileName}$TEMPORARY")
        FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use { channel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
        replace(temporary, path)
    }

    /** Deletes the file at [path] when it exists. Throws [IOException] when the disk refuses. */
    fun delete(path: Path) {
        Files.deleteIfExists(path)
    }

    /** A stamp of the file at [path] (its write time and size) that changes when it is rewritten; null when there is none. */
    fun stamp(path: Path): Long? = try {
        Files.getLastModifiedTime(path).toMillis() * 31 + Files.size(path)
    } catch (e: IOException) {
        null
    }

    /**
     * Keeps at most [max] pull request files of [account], deleting those written longest ago, never those in [keep].
     * Files that cannot be listed or deleted are left.
     */
    fun prunePullRequestFiles(account: AccountId, max: Int, keep: Set<Path>) {
        val folder = accountFolder(account)
        if (!Files.isDirectory(folder)) return
        val files = try {
            Files.walk(folder).use { paths ->
                paths.filter { Files.isRegularFile(it) && it.fileName.toString().let { name -> name.startsWith("pr-") && name.endsWith(EXTENSION) } }.toList()
            }
        } catch (e: IOException) {
            return
        }
        if (files.size <= max) return
        files.filter { it !in keep }
            .sortedBy { stampOrZero(it) }
            .take(files.size - max)
            .forEach { file ->
                try {
                    Files.deleteIfExists(file)
                } catch (e: IOException) {
                    LOCAL_STATE_LOG.debug("An old local state file could not be deleted: ${e.javaClass.simpleName}")
                }
            }
    }

    private fun stampOrZero(path: Path): Long = try {
        Files.getLastModifiedTime(path).toMillis()
    } catch (e: IOException) {
        0
    }

    /** The files moved aside next to the file at [path]. */
    fun setAsideFiles(path: Path): List<Path> {
        val folder = path.parent
        if (!Files.isDirectory(folder)) return emptyList()
        val prefix = "${path.fileName}."
        return try {
            Files.list(folder).use { files ->
                files.toList().filter { file ->
                    val name = file.fileName.toString()
                    name.startsWith("$prefix$NEWER-") || name.startsWith("$prefix$UNREADABLE-")
                }.sorted()
            }
        } catch (e: IOException) {
            emptyList()
        }
    }

    /**
     * Moves the file at [path] aside; true when it is out of the way. When enough copies are aside already, an
     * unreadable file is deleted, but a newer plugin's file is left where it is (false: changes stay in memory).
     */
    private fun setAside(path: Path, label: String): Boolean {
        LOCAL_STATE_LOG.warn("A local state file could not be used ($label) and is set aside")
        if (setAsideFiles(path).size >= MAX_SET_ASIDE) {
            if (label == NEWER) {
                newerKept.add(path)
                return false
            }
            // Enough copies are kept already; this one only holds markers, so it gives way.
            return try {
                Files.deleteIfExists(path)
                true
            } catch (e: IOException) {
                false
            }
        }
        val stamp = now().toEpochMilli()
        for (attempt in 0 until MAX_NAME_ATTEMPTS) {
            val suffix = if (attempt == 0) "" else "-$attempt"
            val target = path.resolveSibling("${path.fileName}.$label-$stamp$suffix")
            try {
                Files.move(path, target)
                return true
            } catch (e: FileAlreadyExistsException) {
                continue
            } catch (e: IOException) {
                LOCAL_STATE_LOG.warn("A local state file could not be moved aside: ${e.javaClass.simpleName}")
                return false
            }
        }
        return false
    }

    /** The account folders under [root], by name. */
    fun accountFolderNames(): Set<String> {
        if (!Files.isDirectory(root)) return emptySet()
        return try {
            Files.list(root).use { entries ->
                entries.toList().filter { Files.isDirectory(it) && it.fileName.toString().startsWith("a-") }.map { it.fileName.toString() }.toSet()
            }
        } catch (e: IOException) {
            emptySet()
        }
    }

    /** The name of [account]'s folder. */
    fun accountFolderName(account: AccountId): String = "a-" + encodeSegment(account.value)

    /**
     * Deletes the account folder named [name] and everything in it; true when nothing is left. Its lock file is
     * deleted too when no one holds it, which is not so while the caller holds the lock: it then stays, empty.
     */
    fun deleteAccountFolder(name: String): Boolean {
        val folder = root.resolve(name)
        var complete = true
        if (Files.exists(folder)) {
            try {
                Files.walk(folder).use { paths ->
                    paths.toList().sortedDescending().forEach { path ->
                        try {
                            Files.deleteIfExists(path)
                        } catch (e: IOException) {
                            complete = false
                        }
                    }
                }
            } catch (e: IOException) {
                complete = false
            }
        }
        try {
            Files.deleteIfExists(root.resolve(name + LOCK))
        } catch (e: IOException) {
            // Another holder still has it open; it holds nothing.
        }
        if (!complete) LOCAL_STATE_LOG.warn("An account's local state could not be deleted completely")
        return complete
    }

    private fun replace(temporary: Path, path: Path) {
        var attempt = 0
        while (true) {
            try {
                try {
                    Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (e: AtomicMoveNotSupportedException) {
                    Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
                }
                return
            } catch (e: FileSystemException) {
                // Windows refuses a replace for a moment while another process reads the file.
                val momentary = e is AccessDeniedException || e.javaClass == FileSystemException::class.java
                if (!momentary || attempt >= REPLACE_PAUSES_MILLIS.size) throw e
                pause(REPLACE_PAUSES_MILLIS[attempt++])
            }
        }
    }

    private fun pause(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private const val EXTENSION = ".json"
        private const val TEMPORARY = ".tmp"
        private const val LOCK = ".lock"
        private const val NEWER = "newer"
        private const val UNREADABLE = "unreadable"
        private const val MAX_NAME_ATTEMPTS = 100
        private const val MAX_SEGMENT = 80
        private const val LOCK_PAUSE_MILLIS = 5L

        /** How long a change waits for another holder of the lock. */
        const val LOCK_WAIT_MILLIS: Long = 5_000

        /** How many unusable copies of one file are kept aside. */
        const val MAX_SET_ASIDE: Int = 3

        private val REPLACE_PAUSES_MILLIS = listOf(10L, 20L, 40L)

        /** Strict, so a file with fields this version does not know is set aside rather than rewritten without them. */
        val JSON: Json = Json {
            ignoreUnknownKeys = false
            encodeDefaults = true
        }

        /**
         * Encodes a path segment: lower-case letters, digits, `_` and `-` stay; every other byte of its UTF-8 form
         * becomes `~` and two hex digits. A long result is cut and given a hash of the whole text. Callers add a fixed
         * prefix, so no segment can be a reserved device name.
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
