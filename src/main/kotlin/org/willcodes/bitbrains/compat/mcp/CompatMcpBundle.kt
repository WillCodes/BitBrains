package org.willcodes.bitbrains.compat.mcp

import com.intellij.DynamicBundle
import org.jetbrains.annotations.Nls
import org.jetbrains.annotations.PropertyKey

private const val BUNDLE = "messages.CompatMcpBundle"

/** User-visible text of the `compat.mcp` component, read from `messages/CompatMcpBundle.properties`. */
internal object CompatMcpBundle {
    private val instance = DynamicBundle(CompatMcpBundle::class.java, BUNDLE)

    /** Returns the message for [key] formatted with [params]; a missing key yields a visible placeholder, not an error. */
    @Nls
    fun message(@PropertyKey(resourceBundle = BUNDLE) key: String, vararg params: Any): String =
        instance.getMessage(key, *params)
}
