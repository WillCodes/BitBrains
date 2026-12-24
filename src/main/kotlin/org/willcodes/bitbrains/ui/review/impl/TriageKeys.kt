package org.willcodes.bitbrains.ui.review.impl

import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.KeyStroke

/**
 * The single keys of the triage view, guarded so that one press is one action:
 * - A key held down (auto-repeat) acts once: a press counts only after that key's release was seen, or after
 *   [STALE_MILLIS] without any press of it (a release that went to another window, such as a confirm dialog, is not
 *   waited for forever).
 * - A key that needs the draft to be settled ([Binding.settled], accepting, rejecting and publishing) also refuses while the draft shown changed
 *   less than [SETTLE_MILLIS] ago, so it only acts on the draft the user was looking at.
 * Used on the UI thread; [clock] gives milliseconds that never jump (not the wall clock).
 */
internal class TriageKeys(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    /**
     * [keyCode] (no modifiers) runs [action] with the draft the view was last told it shows ([shown]); with [settled],
     * only once that draft has stayed for a moment.
     */
    class Binding(val keyCode: Int, val settled: Boolean = false, val action: (shown: Any?) -> Unit)

    private val lastPress = HashMap<Int, Long>()
    /** The draft the view was last told it shows. */
    var shownId: Any? = null
        private set
    private var shownAt: Long = Long.MIN_VALUE / 2

    /** The draft shown now; call it each time the view shows a draft. The same draft (as [id] compares) stays settled. */
    fun shown(id: Any?) {
        val same = id == shownId
        shownId = id
        if (!same) shownAt = clock()
    }

    /** Whether a press of [keyCode] now is a new press, not a repeat of one held down; records it. */
    fun pressed(keyCode: Int): Boolean {
        val now = clock()
        val last = lastPress.put(keyCode, now)
        return last == null || now - last >= STALE_MILLIS
    }

    /** [keyCode] was released: its next press acts. */
    fun released(keyCode: Int) {
        lastPress.remove(keyCode)
    }

    /** Whether the draft shown has stayed long enough, [millis], for a key needing it settled to act. */
    fun settled(millis: Long = SETTLE_MILLIS): Boolean = clock() - shownAt >= millis

    /** Whether a press of [binding]'s key now acts: a new press, and settled when it must be. */
    fun accepts(binding: Binding): Boolean {
        if (!pressed(binding.keyCode)) return false
        return !binding.settled || settled()
    }

    /**
     * Binds [bindings] in [target]'s input map for [condition], with their releases, replacing what the map had for those
     * keys (such as a list's own Space); a key does nothing while [typing].
     */
    fun install(target: JComponent, condition: Int, bindings: List<Binding>, typing: () -> Boolean) {
        val inputs = target.getInputMap(condition)
        for (binding in bindings) {
            val pressName = "bitbrains.triage.press.${binding.keyCode}"
            val releaseName = "bitbrains.triage.release.${binding.keyCode}"
            inputs.put(KeyStroke.getKeyStroke(binding.keyCode, 0, false), pressName)
            inputs.put(KeyStroke.getKeyStroke(binding.keyCode, 0, true), releaseName)
            target.actionMap.put(pressName, object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) {
                    // Recorded while typing too, so a key held from a text field into the list stays one press.
                    val fresh = pressed(binding.keyCode)
                    if (typing() || !fresh) return
                    if (!binding.settled || settled()) binding.action(shownId)
                }
            })
            target.actionMap.put(releaseName, object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) = released(binding.keyCode)
            })
        }
    }

    companion object {
        /** How long the draft shown must have stayed before a key that needs it settled acts. */
        const val SETTLE_MILLIS: Long = 300

        /**
         * How long the draft shown must have stayed before a button acts on it: the next draft, or another button, comes
         * where the user has just clicked, so the second click of a double click must not count.
         */
        const val REPLACED_BUTTON_MILLIS: Long = 600

        /** After this long with no press of a key, a press counts even if its release was not seen. */
        const val STALE_MILLIS: Long = 1500
    }
}
