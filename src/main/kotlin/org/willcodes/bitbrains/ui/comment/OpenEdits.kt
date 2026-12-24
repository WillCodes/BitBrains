package org.willcodes.bitbrains.ui.comment

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ReviewKey

/**
 * What has its text open in an editor in a project, whichever view the editor is in. A comment that is (or is to
 * become) a task can be edited on its card and in the task list; publishing, deleting or converting it from one must not
 * post the stored text, or lose what is typed, while the editor is open in the other.
 */
@Service(Service.Level.PROJECT)
internal class OpenEdits {
    /** The editor [editor] of [item], held by [owner]. */
    private data class Edit(val owner: Any, val key: ReviewKey, val item: EntityId, val editor: Any)

    private val edits = MutableStateFlow<Set<Edit>>(emptySet())

    fun begin(owner: Any, key: ReviewKey, item: EntityId, editor: Any) = edits.update { it + Edit(owner, key, item, editor) }

    fun end(owner: Any, editor: Any) = edits.update { all -> all.filterNotTo(HashSet()) { it.owner === owner && it.editor == editor } }

    /** [owner] is gone with all its editors. */
    fun endAll(owner: Any) = edits.update { all -> all.filterNotTo(HashSet()) { it.owner === owner } }

    fun isOpen(key: ReviewKey, item: EntityId): Boolean = has(edits.value, key, item)

    fun open(key: ReviewKey, item: EntityId): Flow<Boolean> = edits.map { has(it, key, item) }.distinctUntilChanged()

    private fun has(all: Set<Edit>, key: ReviewKey, item: EntityId): Boolean = all.any { it.key == key && it.item == item }

    companion object {
        fun getInstance(project: Project): OpenEdits = project.service<OpenEdits>()
    }
}
