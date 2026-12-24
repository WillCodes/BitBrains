package org.willcodes.bitbrains.ui.list.impl

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.willcodes.bitbrains.core.localstate.LocalStateStore
import org.willcodes.bitbrains.core.localstate.StorageProblem
import org.willcodes.bitbrains.ui.list.UiListBundle
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Says once per IDE session, in a balloon, that some viewed files or unread markers cannot be kept on disk, and why;
 * they still work in memory until the IDE closes.
 */
internal object LocalStateNotice {
    private val shown = AtomicBoolean()

    /** Watches [store] in [scope] and tells [project] the first time anything could not be stored. */
    fun watch(project: Project, scope: CoroutineScope, store: LocalStateStore, notify: (Project, StorageProblem) -> Unit = ::show) {
        scope.launch {
            val problem = store.storageProblem.filterNotNull().first()
            if (shown.compareAndSet(false, true)) notify(project, problem)
        }
    }

    /** The notice's text for [problem]: what is not saved and why, without naming a cause it is not. */
    fun content(problem: StorageProblem): String = when (problem) {
        StorageProblem.FOLDER -> UiListBundle.message("local.state.not.stored.folder")
        StorageProblem.NEWER_FILE -> UiListBundle.message("local.state.not.stored.newer")
    }

    private fun show(project: Project, problem: StorageProblem) {
        NotificationGroupManager.getInstance().getNotificationGroup(GROUP)
            .createNotification(UiListBundle.message("local.state.not.stored.title"), content(problem), NotificationType.WARNING)
            .notify(project)
    }

    /** For tests: lets the notice show again. */
    internal fun resetForTests() = shown.set(false)

    private const val GROUP = "BitBrains Local State"
}
