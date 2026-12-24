package org.willcodes.bitbrains.ui.icons

import com.intellij.icons.AllIcons
import org.willcodes.bitbrains.core.model.BuildState
import javax.swing.Icon

/**
 * The icons that mean the same thing in every view: a verdict, checks that passed, a build's state, publishing. The
 * plugin's descriptors name the fields too, so an action has the icon of what it does.
 */
internal object ReviewIcons {
    /** Approved, by one reviewer or by all, and to approve. */
    @JvmField
    val APPROVED: Icon = AllIcons.RunConfigurations.ToolbarPassed

    /** Every check before merging passed. */
    @JvmField
    val CHECKS_PASSED: Icon = APPROVED

    /** Changes requested, and to request them. */
    @JvmField
    val CHANGES_REQUESTED: Icon = AllIcons.RunConfigurations.ToolbarError

    /** Drafts to be sent to Bitbucket, and to send them. */
    @JvmField
    val PUBLISH: Icon = AllIcons.Actions.Upload

    /** Still running. It stands still, as in a list many could be running at once. */
    @JvmField
    val RUNNING: Icon = AllIcons.Process.Step_1

    fun of(state: BuildState): Icon = when (state) {
        BuildState.SUCCESSFUL -> AllIcons.RunConfigurations.TestPassed
        BuildState.FAILED -> AllIcons.General.Error
        BuildState.INPROGRESS -> RUNNING
        BuildState.STOPPED -> AllIcons.Actions.Suspend
        BuildState.UNKNOWN -> AllIcons.RunConfigurations.TestUnknown
    }
}
