package org.willcodes.bitbrains.ui.diff.impl

import com.intellij.ide.plugins.DynamicPluginListener
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager

/**
 * Closes the pull request diff tabs before the plugin is unloaded: the IDE's own diff editor shows them, so they would
 * otherwise stay open and hold the plugin's classes. It is compiled without the bridges to the interface's default
 * methods, so it neither overrides nor calls the deprecated unload check.
 */
@JvmDefaultWithoutCompatibility
internal class CloseDiffTabsOnUnload : DynamicPluginListener {
    override fun beforePluginUnload(pluginDescriptor: IdeaPluginDescriptor, isUpdate: Boolean) {
        if (pluginDescriptor.pluginId.idString != PLUGIN_ID) return
        ProjectManager.getInstance().openProjects.forEach(::closeTabs)
    }

    /** Closes the pull request diffs open in [project], in every split and every window of the IDE. */
    fun closeTabs(project: Project) {
        val editors = FileEditorManagerEx.getInstanceEx(project)
        val diffs = editors.openFiles.filterIsInstance<PullRequestDiffFile>()
        for (window in editors.windows) diffs.forEach { editors.closeFile(it, window) }
    }

    private companion object {
        const val PLUGIN_ID = "org.willcodes.BitBrains"
    }
}
