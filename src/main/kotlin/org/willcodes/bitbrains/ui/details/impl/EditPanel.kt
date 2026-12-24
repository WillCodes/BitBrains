package org.willcodes.bitbrains.ui.details.impl

import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.CollectionListModel
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.components.panels.Wrapper
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import com.intellij.openapi.application.EDT
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.willcodes.bitbrains.compat.collab.bind
import org.willcodes.bitbrains.compat.collab.bindChild
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.User
import org.willcodes.bitbrains.ui.comment.CommentComponents
import org.willcodes.bitbrains.ui.comment.FieldRow
import org.willcodes.bitbrains.ui.comment.IconControls
import org.willcodes.bitbrains.ui.comment.LineLayout
import org.willcodes.bitbrains.ui.comment.MentionDirectory
import org.willcodes.bitbrains.ui.comment.WrappingRow
import org.willcodes.bitbrains.ui.comment.steadyLink
import org.willcodes.bitbrains.ui.details.EditForm
import org.willcodes.bitbrains.ui.details.EditState
import org.willcodes.bitbrains.ui.details.PullRequestDetailsDataKeys
import org.willcodes.bitbrains.ui.details.PullRequestEditor
import org.willcodes.bitbrains.ui.details.UiDetailsBundle
import org.willcodes.bitbrains.ui.text.OutsideText
import org.willcodes.bitbrains.ui.text.labelAndTooltipText
import org.willcodes.bitbrains.ui.text.plainLabel
import org.willcodes.bitbrains.ui.text.withHtmlDisabled
import java.awt.Dimension
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/** Starts editing the title, description and reviewers in the details view; shown to those who may edit. */
internal class EditPullRequestAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val editor = e.getData(PullRequestDetailsDataKeys.EDITOR)
        e.presentation.isVisible = editor != null && editor.canEdit.value
        e.presentation.isEnabled = editor != null && editor.canEdit.value && editor.state.value == EditState.Idle
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.getData(PullRequestDetailsDataKeys.EDITOR)?.start()
    }
}

/** How long typing a reviewer's name must pause before the server is asked for people of that name. */
private const val SEARCH_PAUSE_MILLIS = 300L

/** Calls [changed] on every change of a text component's document. */
private fun onChange(changed: () -> Unit) = object : DocumentListener {
    override fun insertUpdate(e: DocumentEvent) = changed()
    override fun removeUpdate(e: DocumentEvent) = changed()
    override fun changedUpdate(e: DocumentEvent) = changed()
}

/**
 * The in-place editor of a pull request's title, description (with the comment view's markdown preview) and
 * reviewers (chosen from the workspace's members). Outside text is shown literally. Built for one editing session;
 * its coroutines run in the scope it is built in.
 */
internal object EditPanel {
    fun create(scope: CoroutineScope, editor: PullRequestEditor, context: DetailsViewContext): JComponent {
        val initial = editor.state.value as? EditState.Editing
        val title = JBTextField(initial?.form?.title.orEmpty()).withHtmlDisabled()
        val description = JBTextArea(initial?.form?.description.orEmpty(), 8, 60).withHtmlDisabled().apply {
            lineWrap = true
            wrapStyleWord = true
        }
        fun form(): EditForm? = (editor.state.value as? EditState.Editing)?.form
        title.document.addDocumentListener(onChange { form()?.let { if (it.title != title.text) editor.update(it.copy(title = title.text)) } })
        description.document.addDocumentListener(onChange { form()?.let { if (it.description != description.text) editor.update(it.copy(description = description.text)) } })

        val descriptionScroll = JBScrollPane(description).apply { preferredSize = Dimension(JBUI.scale(480), JBUI.scale(140)) }
        val preview = Wrapper().apply { isOpaque = false }
        val previewToggle = JBCheckBox(UiDetailsBundle.message("edit.preview"))
        var previewScope: Job? = null
        previewToggle.addActionListener {
            previewScope?.cancel()
            if (previewToggle.isSelected) {
                val job = Job(scope.coroutineContext[Job])
                previewScope = job
                val child = CoroutineScope(scope.coroutineContext + job)
                val reviewers = form()?.reviewers.orEmpty()
                val key = (editor.state.value as? EditState.Editing)?.base?.id
                preview.setContent(
                    if (description.text.isBlank()) JBLabel(UiDetailsBundle.message("description.empty"))
                    else CommentComponents.body(child, description.text, MentionDirectory.of(reviewers), context.comments, key?.let(EntityId::PullRequest)),
                )
            }
            descriptionScroll.isVisible = !previewToggle.isSelected
            preview.isVisible = previewToggle.isSelected
            preview.revalidate()
            preview.repaint()
        }

        val chips = WrappingRow(JBUI.scale(12))
        val search = JBTextField().withHtmlDisabled().apply {
            emptyText.text = UiDetailsBundle.message(if (editor.asksServer) "edit.reviewers.search.people" else "edit.reviewers.search")
        }
        val results = CollectionListModel<User>()
        val resultList = JBList(results).apply {
            cellRenderer = UserRenderer()
            visibleRowCount = 5
        }
        fun choose() {
            resultList.selectedValue?.let {
                editor.addReviewer(it)
                search.text = ""
            }
        }
        resultList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount >= 1 && e.button == MouseEvent.BUTTON1) choose()
            }
        })
        resultList.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) choose()
            }
        })
        var searching: Job? = null
        fun refreshResults(typed: Boolean) {
            searching?.cancel()
            val query = search.text
            searching = scope.launch {
                if (typed && editor.nextSearchReads) delay(SEARCH_PAUSE_MILLIS)
                val found = editor.searchMembers(query).filter { user -> form()?.reviewers.orEmpty().none { it.uuid == user.uuid } }
                withContext(Dispatchers.EDT) { results.replaceAll(found) }
            }
        }
        search.document.addDocumentListener(onChange { refreshResults(typed = true) })

        // As high without a text as with one, so the list below does not move while a name is typed.
        val memberNote = plainLabel(" ").apply { foreground = UIUtil.getContextHelpForeground() }
        scope.bind(editor.memberNote) { note ->
            memberNote.text = note?.ifEmpty { null } ?: " "
            memberNote.toolTipText = note?.takeIf { it.isNotEmpty() }?.let(::labelAndTooltipText)
        }
        val status = plainLabel().apply { isVisible = false }
        val spinner = JBLabel(AnimatedIcon.Default()).apply { isVisible = false }
        val conflict = Wrapper().apply { isOpaque = false }
        val save = JButton(UiDetailsBundle.message("edit.save")).apply {
            isOpaque = false
            putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true)
            addActionListener { editor.save() }
        }
        val cancel = steadyLink(UiDetailsBundle.message("edit.cancel")) { editor.cancel() }

        scope.bind(editor.state) { state ->
            val editing = state as? EditState.Editing ?: return@bind
            if (title.text != editing.form.title) title.text = editing.form.title
            if (description.text != editing.form.description) description.text = editing.form.description
            spinner.isVisible = editing.saving
            save.isEnabled = !editing.saving
            cancel.isEnabled = !editing.saving
            title.isEditable = !editing.saving
            description.isEditable = !editing.saving
            status.text = editing.error ?: if (editing.saving) UiDetailsBundle.message("edit.saving") else ""
            status.isVisible = status.text.isNotEmpty()
            status.toolTipText = status.text.takeIf { it.isNotEmpty() }?.let(::labelAndTooltipText)
            status.foreground = if (editing.error != null) NamedColorUtil.getErrorForeground() else UIUtil.getContextHelpForeground()
        }
        scope.bind(editor.state.map { (it as? EditState.Editing)?.form?.reviewers.orEmpty() }.distinctUntilChanged()) { reviewers ->
            chips.removeAll()
            if (reviewers.isEmpty()) chips.add(plainLabel(UiDetailsBundle.message("edit.reviewers.none")).apply { foreground = UIUtil.getContextHelpForeground() })
            reviewers.forEach { user ->
                val name = plainLabel(OutsideText.line(user.displayName)).apply { toolTipText = labelAndTooltipText(text) }
                // A name too long for the row is cut off, never the control that removes it.
                chips.add(JPanel(LineLayout(JBUI.scale(2), shrinking = name)).apply {
                    isOpaque = false
                    add(name)
                    val remove = UiDetailsBundle.message("edit.reviewers.remove")
                    add(IconControls.button(IconControls.DISMISS, remove) { editor.removeReviewer(user) }.apply {
                        IconControls.describe(this, UiDetailsBundle.message("edit.reviewers.remove.name", OutsideText.line(user.displayName)), remove)
                    })
                })
            }
            chips.revalidate()
            chips.repaint()
            // Also the first search, as the form opens: a second one would ask again for members that could not be read.
            refreshResults(typed = false)
        }
        scope.bindChild(editor.state.map { (it as? EditState.Editing)?.newer }.distinctUntilChanged(), conflict) { _, newer ->
            if (newer == null) JPanel().apply { isOpaque = false }
            else JPanel(VerticalLayout(4)).apply {
                isOpaque = false
                border = JBUI.Borders.compound(JBUI.Borders.customLine(NamedColorUtil.getErrorForeground(), 1), JBUI.Borders.empty(6))
                add(plainLabel(UiDetailsBundle.message("edit.conflict")).apply { foreground = NamedColorUtil.getErrorForeground() })
                add(plainLabel(UiDetailsBundle.message("edit.conflict.title", OutsideText.line(newer.title))))
                add(JBTextArea(OutsideText.block(newer.description)).withHtmlDisabled().apply {
                    isEditable = false
                    lineWrap = true
                    wrapStyleWord = true
                    isOpaque = false
                    rows = minOf(6, maxOf(1, newer.description.lines().size))
                })
                add(plainLabel(UiDetailsBundle.message("edit.conflict.reviewers", newer.reviewers.joinToString(", ") { OutsideText.line(it.displayName) }.ifEmpty { "\u2014" })))
                add(JPanel(HorizontalLayout(12)).apply {
                    isOpaque = false
                    add(ActionLink(UiDetailsBundle.message("edit.conflict.overwrite")) { editor.save(overwrite = true) })
                    add(ActionLink(UiDetailsBundle.message("edit.conflict.take")) { editor.takeNewer() })
                })
            }
        }

        return JPanel(VerticalLayout(6)).apply {
            isOpaque = false
            add(JBLabel(UiDetailsBundle.message("edit.title")))
            add(title)
            add(JPanel(HorizontalLayout(8)).apply {
                isOpaque = false
                add(JBLabel(UiDetailsBundle.message("edit.description")))
                add(previewToggle)
            })
            add(descriptionScroll)
            add(preview.apply { isVisible = false })
            add(JBLabel(UiDetailsBundle.message("edit.reviewers")))
            add(chips)
            add(search)
            add(memberNote)
            add(JBScrollPane(resultList).apply { preferredSize = Dimension(JBUI.scale(320), JBUI.scale(100)) })
            add(conflict)
            add(FieldRow(leading = listOf(spinner, status), cancel = cancel, buttons = listOf(save)))
        }
    }

    /** A member in the reviewer chooser: name and nickname, never read as HTML. */
    class UserRenderer : SimpleListCellRenderer<User>() {
        init {
            // Before any text is set: a label decides whether to read its text as HTML when the text is set.
            withHtmlDisabled()
        }

        override fun customize(list: JList<out User>, value: User?, index: Int, selected: Boolean, hasFocus: Boolean) {
            text = value?.let { user ->
                val nickname = user.nickname?.takeIf { it.isNotBlank() && it != user.displayName }
                OutsideText.line(if (nickname == null) user.displayName else "${user.displayName} ($nickname)")
            }.orEmpty()
        }
    }
}
