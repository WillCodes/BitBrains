package org.willcodes.bitbrains.ui.toolwindow.impl

import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.IdeFrame
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ex.ToolWindowManagerListener

/** Refreshes the pull request list (rate-limited) when the tool window is shown. */
@JvmDefaultWithoutCompatibility
internal class RefreshOnToolWindowShown(private val project: Project) : ToolWindowManagerListener {
    override fun toolWindowShown(toolWindow: ToolWindow) {
        if (toolWindow.id == TOOL_WINDOW_ID) PullRequestsToolWindow.getInstance(project).refreshIfVisible()
    }
}

/** Refreshes the pull request list (rate-limited) of the frame's project when the IDE regains focus and its tool window is visible. */
@JvmDefaultWithoutCompatibility
internal class RefreshOnIdeActivated : ApplicationActivationListener {
    override fun applicationActivated(ideFrame: IdeFrame) {
        val project = ideFrame.project ?: return
        if (project.isDisposed) return
        PullRequestsToolWindow.getInstance(project).refreshIfVisible()
    }
}
