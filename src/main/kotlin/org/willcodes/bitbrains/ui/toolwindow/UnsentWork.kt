package org.willcodes.bitbrains.ui.toolwindow

/**
 * A tab's content, or a part of it, that may hold work the user has not sent yet, such as text typed into a form.
 * When the user closes such a tab, the tool window asks before the work is lost.
 */
internal interface UnsentWork {
    /** True while closing the tab would lose something the user typed. Called on the UI thread. */
    fun holdsUnsentWork(): Boolean
}
