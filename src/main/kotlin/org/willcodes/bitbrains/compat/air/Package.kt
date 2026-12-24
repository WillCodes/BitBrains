/**
 * The bridge to JetBrains Air: opens Air's agent prompt with prepared review text, reached only through
 * Air's registered action id and data-key name, never through Air's classes.
 *
 * Only this package may name Air action ids, data keys or types. Its registrations live in
 * `bitbrains-with-air.xml`, which loads only when the Air plugin is present and enabled; callers check
 * availability first and fall back to copying the request to the clipboard.
 */
package org.willcodes.bitbrains.compat.air
