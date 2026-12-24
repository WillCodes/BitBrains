package org.willcodes.bitbrains.ui.comment

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.progress.ProcessCanceledException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf

/** A link [length] characters long, found in comment text, opening [address] (an `http` or `https` address). */
internal data class TextLink(val length: Int, val address: String)

/**
 * Turns words in ordinary comment text into links, such as issue keys into links to the issue, and says what to show
 * when the pointer rests on such a link. Registered by other components; comment bodies and descriptions ask every
 * registered provider.
 */
internal interface CommentTextLinks {
    /**
     * The link starting exactly at [start] in [text], or null. Asked only for ordinary text: never inside code, a link's
     * text or a web address. Called off the UI thread, for many positions: must be quick and do no I/O. A link whose
     * address is not an `http` or `https` address is not written.
     */
    fun linkAt(text: String, start: Int): TextLink?

    /**
     * What the pointer resting on a link to [address] shows, as lines of plain text (never markup), emitted again as
     * more is known; null when [address] is not this provider's. Collected on the UI thread while the pointer rests on
     * the link and cancelled when it leaves.
     */
    fun hover(address: String): Flow<List<String>>?

    /** Emits at once, and again whenever [linkAt] may answer differently for the same text, so text shown is written anew. */
    val changes: Flow<Unit> get() = flowOf(Unit)

    companion object {
        val EP_NAME: ExtensionPointName<CommentTextLinks> = ExtensionPointName("org.willcodes.BitBrains.commentTextLinks")

        /** No links. */
        val NONE: CommentTextLinks = object : CommentTextLinks {
            override fun linkAt(text: String, start: Int): TextLink? = null

            override fun hover(address: String): Flow<List<String>>? = null
        }

        /** Every registered provider together: the first link any of them finds, the first hover any of them claims. */
        fun registered(): CommentTextLinks {
            val providers = EP_NAME.extensionList
            if (providers.isEmpty()) return NONE
            return guarded(providers)
        }

        /**
         * [providers] together, each guarded: a provider that fails (outside cancellation) finds no link and offers no
         * hover, and a hover that fails ends quietly, so no provider can break the text it is asked about. [changes]
         * emits at once whatever the providers do, so the text never waits for one of them.
         */
        fun guarded(providers: List<CommentTextLinks>): CommentTextLinks = object : CommentTextLinks {
            override fun linkAt(text: String, start: Int): TextLink? = providers.firstNotNullOfOrNull { provider ->
                quietly { provider.linkAt(text, start) }
            }

            override fun hover(address: String): Flow<List<String>>? = providers.firstNotNullOfOrNull { provider ->
                quietly { provider.hover(address) }?.catch { e -> if (e is CancellationException || e is ProcessCanceledException) throw e }
            }

            override val changes: Flow<Unit>
                get() = if (providers.isEmpty()) flowOf(Unit) else combine(
                    providers.map { provider ->
                        flow {
                            emit(Unit)
                            emitAll(provider.changes)
                        }.catch { e -> if (e is CancellationException || e is ProcessCanceledException) throw e else emit(Unit) }
                    },
                ) { }
        }

        private inline fun <T> quietly(block: () -> T?): T? = try {
            block()
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.warn("A text link provider failed (${e.javaClass.simpleName})")
            null
        }

        private val LOG = Logger.getInstance("bitbrains.comment")
    }
}
