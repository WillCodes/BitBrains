/**
 * Plugin-owned wrappers around the parts of the platform's review framework that are marked internal:
 * list cell rendering options, search panels, comment UI helpers, the markdown comment editor, timeline
 * diff snippets, and the coroutine and Swing binding helpers.
 *
 * This is the only package allowed to use those internal classes and members (the build's architecture
 * check enforces it). Each wrapper exposes a small function or interface with the same purpose, so a
 * breaking platform change is fixed here alone. The framework's non-internal API is used directly by the
 * UI packages and does not belong here.
 */
package org.willcodes.bitbrains.compat.collab

