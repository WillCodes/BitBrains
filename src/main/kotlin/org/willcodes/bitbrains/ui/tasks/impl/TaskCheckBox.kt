package org.willcodes.bitbrains.ui.tasks.impl

import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.JBCheckBox
import java.awt.Graphics

/** A task's checkbox; while [busy] a busy icon shows in the place of the box, which keeps its size. */
internal class TaskCheckBox : JBCheckBox() {
    private val spinner = AnimatedIcon.Default()

    var busy: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }

    init {
        isOpaque = false
    }

    override fun paintComponent(g: Graphics) {
        if (busy) spinner.paintIcon(this, g, (width - spinner.iconWidth) / 2, (height - spinner.iconHeight) / 2) else super.paintComponent(g)
    }
}
