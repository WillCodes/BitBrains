package org.willcodes.bitbrains.core.drafts.impl

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.util.SystemInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import org.willcodes.bitbrains.core.drafts.AnchorStatus
import org.willcodes.bitbrains.core.drafts.Draft
import org.willcodes.bitbrains.core.drafts.DraftAddResult
import org.willcodes.bitbrains.core.drafts.DraftEditResult
import org.willcodes.bitbrains.core.drafts.NewDraft
import org.willcodes.bitbrains.core.drafts.SetAsideDraftFile
import org.willcodes.bitbrains.core.drafts.SetAsideRestoreResult
import org.willcodes.bitbrains.core.drafts.TriageState
import org.willcodes.bitbrains.core.model.AccountId
import org.willcodes.bitbrains.core.model.CommentAnchor
import org.willcodes.bitbrains.core.model.DraftId
import org.willcodes.bitbrains.core.model.EntityId
import org.willcodes.bitbrains.core.model.ReviewKey
import java.nio.file.Path
import kotlinx.coroutines.flow.StateFlow

/**
 * Where drafts are kept: `bitbrains/drafts` in the IDE's configuration folder ([PathManager.getConfigDir], which
 * follows `idea.config.path`), so each IDE product and version has its own drafts. They are plain files, not a
 * component's state: Settings Sync and settings export only carry component state and schemes, so the drafts
 * are neither synced nor exported. A new IDE version that imports the previous version's configuration copies
 * them with the rest of the folder. Never in a project.
 *
 * Earlier versions of the plugin kept drafts in one folder of the user's local application data, shared by every
 * IDE ([earlierOrNull]); they are moved from there (see [DraftFolderMove]):
 * - Windows: `%LOCALAPPDATA%\JetBrains\BitBrains\drafts`.
 * - macOS: `~/Library/Application Support/JetBrains/BitBrains/drafts`; Linux: `$XDG_DATA_HOME/JetBrains/BitBrains/drafts`
 *   (by default `~/.local/share/...`): the platform's common data folder.
 *
 * In unit-test mode the configuration folder is the test run's own, and the earlier folder is never looked at, so
 * tests never touch the user's drafts.
 */
internal object DraftsLocation {
    /** The folder, or null when it cannot be found (the platform reports that by throwing). */
    fun rootOrNull(): Path? = try {
        rootIn(PathManager.getConfigDir())
    } catch (e: RuntimeException) {
        DRAFTS_LOG.warn("The drafts folder is not available: ${e.javaClass.simpleName}")
        null
    }

    /** The drafts folder in the configuration folder [configDir]. */
    fun rootIn(configDir: Path): Path = configDir.resolve("bitbrains").resolve("drafts")

    /**
     * Where earlier versions kept drafts, as the folder and the topmost folder that may be removed once empty; null
     * in unit-test mode, or when it cannot be found, or it and [current] are one inside the other.
     */
    fun earlierOrNull(current: Path): Pair<Path, Path>? = try {
        val application = ApplicationManager.getApplication()
        if (application == null || application.isUnitTestMode) {
            null
        } else {
            val top = localDataRoot().resolve("BitBrains")
            val earlier = top.resolve("drafts")
            val a = earlier.toAbsolutePath().normalize()
            val b = current.toAbsolutePath().normalize()
            // Either folder inside the other (a configuration folder placed there): moving would walk its own files.
            if (a.startsWith(b) || b.startsWith(a)) null else earlier to top
        }
    } catch (e: RuntimeException) {
        DRAFTS_LOG.warn("The earlier drafts folder is not available: ${e.javaClass.simpleName}")
        null
    }

    private fun localDataRoot(): Path {
        if (!SystemInfo.isWindows) return PathManager.getCommonDataPath()
        val local = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: Path.of(System.getProperty("user.home"), "AppData", "Local")
        return local.resolve("JetBrains")
    }
}

/**
 * Passes every call on to the store [target] gives, asked for on each call, so that store can be made on first use.
 * Each member is written out, also those with a default in the interface: one left out would answer with that default.
 */
internal open class ForwardingDraftStore(private val target: () -> DraftStoreInternal) : DraftStoreInternal {
    private val core: DraftStoreInternal get() = target()

    override val setAside: StateFlow<List<SetAsideDraftFile>> get() = core.setAside

    override suspend fun restoreSetAside(file: SetAsideDraftFile): SetAsideRestoreResult = core.restoreSetAside(file)

    override suspend fun discardSetAside(file: SetAsideDraftFile): Boolean = core.discardSetAside(file)

    override suspend fun drafts(key: ReviewKey): StateFlow<List<Draft>> = core.drafts(key)

    override suspend fun add(draft: NewDraft): DraftAddResult = core.add(draft)

    override suspend fun publishOutcomeUnknown(key: ReviewKey): StateFlow<Set<EntityId.Draft>> = core.publishOutcomeUnknown(key)

    override suspend fun editDraft(account: AccountId, id: EntityId.Draft, text: String, anchor: CommentAnchor?, baseCommit: String?): DraftEditResult =
        core.editDraft(account, id, text, anchor, baseCommit)

    override suspend fun edit(account: AccountId, id: EntityId.Draft, text: String, anchor: CommentAnchor?, baseCommit: String?): Draft? =
        core.edit(account, id, text, anchor, baseCommit)

    override suspend fun editInTriage(account: AccountId, id: EntityId.Draft, text: String): DraftEditResult = core.editInTriage(account, id, text)

    override suspend fun updateAnchor(account: AccountId, id: EntityId.Draft, anchor: CommentAnchor?, status: AnchorStatus, baseCommit: String?): Draft? =
        core.updateAnchor(account, id, anchor, status, baseCommit)

    override suspend fun setAsTask(account: AccountId, id: EntityId.Draft, asTask: Boolean): DraftEditResult = core.setAsTask(account, id, asTask)

    override suspend fun setTriage(shown: Draft, state: TriageState): Draft? = core.setTriage(shown, state)

    override suspend fun moveToPullRequest(account: AccountId, id: EntityId.Draft, shown: Draft?): Draft? = core.moveToPullRequest(account, id, shown)

    override suspend fun discard(account: AccountId, id: EntityId.Draft): Boolean = core.discard(account, id)

    override suspend fun markPublished(account: AccountId, id: EntityId.Draft, remote: EntityId): Draft? = core.markPublished(account, id, remote)

    override suspend fun find(account: AccountId, id: EntityId.Draft): Draft? = core.find(account, id)

    override suspend fun resolve(account: AccountId, id: EntityId.Draft): EntityId? = core.resolve(account, id)

    override suspend fun isBeingPublished(account: AccountId, id: EntityId.Draft): Boolean = core.isBeingPublished(account, id)

    override suspend fun beginPublish(key: ReviewKey, record: PublishMarker, expected: ExpectedDraft?): PublishStart = core.beginPublish(key, record, expected)

    override suspend fun endPublish(account: AccountId, id: EntityId.Draft, keepRecord: Boolean) = core.endPublish(account, id, keepRecord)

    override suspend fun interruptedPublishes(key: ReviewKey): List<PublishMarker> = core.interruptedPublishes(key)

    override suspend fun settleInterrupted(key: ReviewKey, record: PublishMarker): Boolean = core.settleInterrupted(key, record)

    override suspend fun settlePublished(key: ReviewKey, record: PublishMarker, remote: EntityId): Draft? = core.settlePublished(key, record, remote)

    override suspend fun recordPosted(account: AccountId, id: EntityId.Draft, commentId: Long): Draft? = core.recordPosted(account, id, commentId)

    override suspend fun settlePosted(key: ReviewKey, record: PublishMarker, commentId: Long): Draft? = core.settlePosted(key, record, commentId)

    override suspend fun frozen(key: ReviewKey): Set<DraftId> = core.frozen(key)

    override fun settling(key: ReviewKey): Mutex = core.settling(key)

    override fun hold(key: ReviewKey, holder: CoroutineScope) = core.hold(key, holder)

    override suspend fun <T> whilePublishing(key: ReviewKey, block: suspend () -> T): T = core.whilePublishing(key, block)

    override suspend fun publishedItems(key: ReviewKey): Set<EntityId> = core.publishedItems(key)

    override suspend fun updateAnchorIfUnchanged(expected: Draft, anchor: CommentAnchor?, status: AnchorStatus, baseCommit: String?): Draft? =
        core.updateAnchorIfUnchanged(expected, anchor, status, baseCommit)
}

/** The application service. The folder is resolved on first use, never while the service is being created. */
internal class DraftStoreImpl private constructor(private val lazyCore: Lazy<DraftStoreCore>) : ForwardingDraftStore({ lazyCore.value }), Disposable {
    constructor(scope: CoroutineScope) : this(
        lazy {
            val root = DraftsLocation.rootOrNull()
            val files = DraftFiles(root ?: Path.of("unavailable"))
            val earlier = root?.let { DraftsLocation.earlierOrNull(it) }?.let { (folder, top) -> DraftFolderMove(DraftFiles(folder), files, top) }
            DraftStoreCore(scope, files, storageProblem = root == null, earlierFolder = earlier)
        },
    )

    override fun dispose() {
        if (lazyCore.isInitialized()) lazyCore.value.writePending()
    }
}
