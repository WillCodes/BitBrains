package org.willcodes.bitbrains.core.links

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.serviceOrNull

/**
 * Follows links of this plugin inside the IDE, so a link in a comment or description opens its place directly
 * instead of going through the browser. An application service.
 */
internal interface InIdeLinks {
    /** Starts following [address] when it is a link of this plugin and returns true; returns false for any other text. */
    fun follow(address: String): Boolean

    companion object {
        /** The service, or null when it is not available (no application, or the component is not loaded). */
        fun getInstanceOrNull(): InIdeLinks? = ApplicationManager.getApplication()?.serviceOrNull()
    }
}