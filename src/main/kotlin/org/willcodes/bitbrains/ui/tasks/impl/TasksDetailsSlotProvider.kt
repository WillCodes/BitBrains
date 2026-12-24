package org.willcodes.bitbrains.ui.tasks.impl

import kotlinx.coroutines.CoroutineScope
import org.willcodes.bitbrains.ui.details.DetailsSlot
import org.willcodes.bitbrains.ui.details.DetailsSlotContext
import org.willcodes.bitbrains.ui.details.PullRequestDetailsSlotProvider
import org.willcodes.bitbrains.ui.tasks.TasksPanel
import javax.swing.JComponent

/**
 * Shows the tasks panel in the details view, with what stands between the pull request and a merge: open tasks are
 * one of Bitbucket's merge conditions.
 */
internal class TasksDetailsSlotProvider : PullRequestDetailsSlotProvider {
    override fun create(slot: DetailsSlot, scope: CoroutineScope, context: DetailsSlotContext): JComponent? =
        if (slot == DetailsSlot.MERGE_CHECKS) TasksPanel.create(context.project, scope, context.key, context.session) else null
}
