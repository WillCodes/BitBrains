package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.ui.CollectionListModel
import org.willcodes.bitbrains.ui.timeline.TimelineItem

/**
 * Brings a list model to a new list of entries with few changes: an entry that is still there and equal keeps its
 * place in the model (and so its component), a changed entry is replaced where it is, and only entries that came or
 * went are inserted or removed.
 */
internal object TimelineListSync {
    fun sync(model: CollectionListModel<TimelineItem>, items: List<TimelineItem>) {
        val wanted = items.mapTo(HashSet()) { it.id }
        // Entries that went away.
        for (index in model.size - 1 downTo 0) {
            if (model.getElementAt(index).id !in wanted) model.remove(index)
        }
        for ((index, item) in items.withIndex()) {
            if (index < model.size) {
                val current = model.getElementAt(index)
                if (current.id == item.id) {
                    if (current != item) model.setElementAt(item, index)
                    continue
                }
                // The entry is further down (others were inserted before it) or moved: take it out and put it here.
                val later = (index + 1 until model.size).firstOrNull { model.getElementAt(it).id == item.id }
                if (later != null) model.remove(later)
            }
            model.add(index, item)
        }
        while (model.size > items.size) model.remove(model.size - 1)
    }
}
