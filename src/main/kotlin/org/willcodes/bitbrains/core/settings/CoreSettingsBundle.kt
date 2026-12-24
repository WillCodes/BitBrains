package org.willcodes.bitbrains.core.settings

import com.intellij.DynamicBundle
import org.jetbrains.annotations.Nls
import org.jetbrains.annotations.PropertyKey
import java.util.function.Supplier

private const val BUNDLE = "messages.CoreSettingsBundle"

/** User-visible text of the `core.settings` component, read from `messages/CoreSettingsBundle.properties`. */
internal object CoreSettingsBundle {
    private val instance = DynamicBundle(CoreSettingsBundle::class.java, BUNDLE)

    /** Returns the message for [key] formatted with [params]; a missing key yields a visible placeholder, not an error. */
    @Nls
    fun message(@PropertyKey(resourceBundle = BUNDLE) key: String, vararg params: Any): String =
        instance.getMessage(key, *params)

    /** Returns a supplier that formats the message for [key] when asked, following the IDE language at that time. */
    fun lazyMessage(@PropertyKey(resourceBundle = BUNDLE) key: String, vararg params: Any): Supplier<@Nls String> =
        instance.getLazyMessage(key, *params)
}
