package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.collaboration.file.ComplexPathVirtualFileWithoutContent
import com.intellij.ide.FileIconProvider
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.FileEditorOpenRequest
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.util.Iconable
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.vcs.editor.ComplexPathVirtualFileSystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.PrId
import org.willcodes.bitbrains.core.model.RepoRef
import org.willcodes.bitbrains.core.model.ReviewKey
import org.willcodes.bitbrains.ui.timeline.UiTimelineBundle
import org.willcodes.bitbrains.ui.toolwindow.PullRequestEditorFile
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.swing.Icon

/** Identifies this run of the IDE in timeline file paths, so a path saved by an earlier run never finds a file. */
private val SESSION_ID: String = UUID.randomUUID().toString()

/** The address of a pull request timeline file: this IDE run, the project and the pull request as seen through an account. */
internal data class TimelinePath(override val sessionId: String, override val projectHash: String, val key: ReviewKey) : ComplexPathVirtualFileSystem.ComplexPath {
    /** True when the path was made by this run of the IDE. */
    val isCurrentRun: Boolean get() = sessionId == SESSION_ID

    companion object {
        fun of(project: Project, key: ReviewKey): TimelinePath = TimelinePath(SESSION_ID, project.locationHash, key)
    }
}

/** Writes and reads [TimelinePath]s as `/`-separated, URL-encoded parts. */
internal object TimelinePathSerializer : ComplexPathVirtualFileSystem.ComplexPathSerializer<TimelinePath> {
    override fun serialize(path: TimelinePath): String = listOf(
        path.sessionId,
        path.projectHash,
        path.key.account.value,
        path.key.pr.repo.workspace,
        path.key.pr.repo.slug,
        path.key.pr.number.toString(),
    ).joinToString("/") { URLEncoder.encode(it, Charsets.UTF_8) }

    /** Throws [IllegalArgumentException] for a path this serializer did not write. */
    override fun deserialize(rawPath: String): TimelinePath {
        val parts = rawPath.split('/').map { URLDecoder.decode(it, Charsets.UTF_8) }
        require(parts.size == 6) { "Not a timeline path" }
        val number = requireNotNull(parts[5].toLongOrNull()) { "Not a pull request number" }
        return TimelinePath(parts[0], parts[1], ReviewKey(AccountId(parts[2]), PrId(RepoRef(parts[3], parts[4]), number)))
    }
}

/**
 * The file system of timeline files. It finds only files opened in this run of the IDE: a timeline tab saved when
 * the IDE closed is not restored, so nothing is read from Bitbucket at start-up.
 */
internal class TimelineFileSystem : ComplexPathVirtualFileSystem<TimelinePath>(TimelinePathSerializer) {
    override fun getProtocol(): String = PROTOCOL

    override fun findOrCreateFile(project: Project, path: TimelinePath): PullRequestTimelineFile? =
        if (path.isCurrentRun) TimelineFiles.getInstance(project).existing(path.key) else null

    companion object {
        const val PROTOCOL: String = "bitbrains-timeline"

        fun getInstance(): TimelineFileSystem = VirtualFileManager.getInstance().getFileSystem(PROTOCOL) as TimelineFileSystem
    }
}

/** The editor-tab file of one pull request's timeline. Files of the same project and key are equal. */
internal class PullRequestTimelineFile(val project: Project, override val key: ReviewKey) : ComplexPathVirtualFileWithoutContent(SESSION_ID), PullRequestEditorFile {
    override fun getFileSystem(): ComplexPathVirtualFileSystem<*> = TimelineFileSystem.getInstance()

    override fun getName(): String = "pull-request-${key.pr.number}"

    override fun getPresentableName(): String = UiTimelineBundle.message("file.name", key.pr.number.toString())

    override fun getPath(): String = TimelinePathSerializer.serialize(TimelinePath.of(project, key))

    override fun getPresentablePath(): String = UiTimelineBundle.message("file.path", key.pr.repo.fullName, key.pr.number.toString())

    override fun isValid(): Boolean = !project.isDisposed

    override fun equals(other: Any?): Boolean = other is PullRequestTimelineFile && other.project == project && other.key == key

    override fun hashCode(): Int = key.hashCode()
}

/** Gives timeline files the pull request icon, in their editor tabs and wherever else the IDE shows a file with its icon. */
internal class TimelineFileIconProvider : FileIconProvider, DumbAware {
    override fun getIcon(file: VirtualFile, @Iconable.IconFlags flags: Int, project: Project?): Icon? = if (file is PullRequestTimelineFile) ICON else null

    private companion object {
        val ICON: Icon by lazy { IconLoader.getIcon("/icons/bitbrains/pullRequests.svg", TimelineFileIconProvider::class.java) }
    }
}

/** Forgets a timeline file when its last tab in any window closes. */
internal class TimelineFileClosedListener(private val project: Project) : FileEditorManagerListener {
    override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
        if (file is PullRequestTimelineFile && file.project == project && !source.isFileOpen(file)) TimelineFiles.getInstance(project).forget(file)
    }
}

/**
 * The project's timeline files, one per key, so opening a timeline again finds the tab already open. Its scope is the
 * parent of every timeline editor's work.
 */
@Service(Service.Level.PROJECT)
internal class TimelineFiles(private val project: Project, val scope: CoroutineScope) {
    private val files = ConcurrentHashMap<ReviewKey, PullRequestTimelineFile>()

    /** The timeline file of [key], created on first use. */
    fun file(key: ReviewKey): PullRequestTimelineFile = files.computeIfAbsent(key) { PullRequestTimelineFile(project, it) }

    /** The timeline file of [key] if one was made in this run and its tab is open (or was never closed), or null. */
    fun existing(key: ReviewKey): PullRequestTimelineFile? = files[key]

    /** Forgets [file] once its last tab closed; opening the timeline again makes a new file for its key. */
    fun forget(file: PullRequestTimelineFile) {
        files.remove(file.key, file)
        // A comment asked for that no editor took is not shown when the timeline is opened again later.
        reveals[file.key]?.value = null
    }

    /** Shows a file in an editor tab, selecting the tab when the file is already open; replaced in tests. */
    @Volatile
    var showInEditor: (PullRequestTimelineFile, Boolean) -> Unit = { file, focus ->
        FileEditorManager.getInstance(project).requestOpenFile(file, FileEditorOpenRequest.withFocus(focus).withReuseOpen(true))
    }

    /** Opens [key]'s timeline file in an editor tab, or selects its tab; on the UI thread. */
    fun open(key: ReviewKey, focus: Boolean) = showInEditor(file(key), focus)

    private val reveals = ConcurrentHashMap<ReviewKey, MutableStateFlow<EntityId?>>()

    /** The comment [key]'s timeline is asked to scroll to, until its editor takes it ([takeReveal]); null for none. */
    fun reveals(key: ReviewKey): StateFlow<EntityId?> = revealsOf(key).asStateFlow()

    /** Takes [comment] as shown when it is still the one asked for, so it is not shown again. */
    fun takeReveal(key: ReviewKey, comment: EntityId) {
        revealsOf(key).compareAndSet(comment, null)
    }

    /** Opens [key]'s timeline, focused, and scrolls it to [comment]'s thread once it is shown; on the UI thread. */
    fun open(key: ReviewKey, comment: EntityId) {
        revealsOf(key).value = comment
        open(key, focus = true)
    }

    private fun revealsOf(key: ReviewKey) = reveals.computeIfAbsent(key) { MutableStateFlow(null) }

    companion object {
        fun getInstance(project: Project): TimelineFiles = project.service()
    }
}
