package org.willcodes.bitbrains.ui.details

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.SettingsCategory
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.xmlb.annotations.XMap

/** The sections of the details view that fold away under their header; [expandedAtFirst] is how each is until the user says otherwise. */
internal enum class FoldingSection(val expandedAtFirst: Boolean) {
    REVIEWERS(expandedAtFirst = true),
    BUILDS(expandedAtFirst = false),
    MERGE_CHECKS(expandedAtFirst = true),
    TASKS(expandedAtFirst = true),
}

/** Remembers which [FoldingSection]s the user keeps expanded, for every pull request. */
internal interface SectionChoices {
    fun isExpanded(section: FoldingSection): Boolean

    fun setExpanded(section: FoldingSection, expanded: Boolean)

    /** Remembers the choices in memory only. */
    class InMemory : SectionChoices {
        private val chosen = HashMap<FoldingSection, Boolean>()

        override fun isExpanded(section: FoldingSection): Boolean = chosen[section] ?: section.expandedAtFirst

        override fun setExpanded(section: FoldingSection, expanded: Boolean) {
            chosen[section] = expanded
        }
    }

    companion object {
        fun getInstance(): SectionChoices = ApplicationManager.getApplication().service()
    }
}

/** The choices of this machine, in a file of their own. An application service. Only what the user chose is kept. */
@State(
    name = "BitBrainsDetailsSections",
    storages = [Storage("bitbrains-details-sections.xml", roamingType = RoamingType.DISABLED, exportable = false)],
    category = SettingsCategory.OTHER,
    exportable = false,
)
internal class LocalSectionChoices : SectionChoices, PersistentStateComponent<LocalSectionChoices.Stored> {
    /** The stored form: by section name, whether it is expanded. */
    class Stored {
        @XMap
        var expanded: MutableMap<String, Boolean> = LinkedHashMap()
    }

    @Volatile
    private var chosen: Map<String, Boolean> = emptyMap()

    override fun isExpanded(section: FoldingSection): Boolean = chosen[section.name] ?: section.expandedAtFirst

    @Synchronized
    override fun setExpanded(section: FoldingSection, expanded: Boolean) {
        chosen = chosen + (section.name to expanded)
    }

    override fun getState(): Stored = Stored().also { it.expanded.putAll(chosen) }

    @Synchronized
    override fun loadState(stored: Stored) {
        chosen = stored.expanded.toMap()
    }
}
