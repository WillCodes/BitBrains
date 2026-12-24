package org.willcodes.bitbrains.core.account

import org.willcodes.bitbrains.core.model.BitbucketError
import org.willcodes.bitbrains.core.model.LOCAL_REFUSAL_FIELD_PREFIX
import org.willcodes.bitbrains.core.model.plainText

/**
 * What signing in to a Bitbucket Data Center server needs from its client, and the two refusals the client gives
 * before a token is accepted. Checking a token (`UsersApi.currentUser` of a token-checking client) answers:
 *
 * - [tooOld] when the server's version is below [MINIMUM_VERSION] (see [isSupportedVersion]); nothing is stored.
 * - [userNameNeeded] when the server does not say who the token belongs to and no user name was given; the sign-in
 *   dialog then asks for the user name and checks again with it.
 *
 * Both are refusals the plugin makes itself ([BitbucketError.Rejected.isLocalRefusal]); their texts are for display.
 */
internal object DataCenterSignIn {
    /** The oldest Bitbucket Data Center version the plugin works with. */
    const val MINIMUM_VERSION: String = "9.3"

    /** The field of the refusal of a server older than [MINIMUM_VERSION]. */
    const val VERSION_FIELD: String = LOCAL_REFUSAL_FIELD_PREFIX + "serverVersion"

    /** The field of the refusal that asks for the user name the token belongs to. */
    const val USER_NAME_FIELD: String = LOCAL_REFUSAL_FIELD_PREFIX + "userName"

    private const val MAX_VERSION_LENGTH = 40
    private val VERSION = Regex("""(\d{1,6})\.(\d{1,6})(?:[.\-+].*)?""")
    private val MINIMUM = parts(MINIMUM_VERSION) ?: (0 to 0)

    /**
     * True when [version] (as the server reports it, such as `10.2.11` or `9.3.0-rc1`) is [MINIMUM_VERSION] or later.
     * A version that cannot be read is not supported.
     */
    fun isSupportedVersion(version: String): Boolean {
        val (major, minor) = parts(version.trim()) ?: return false
        return major > MINIMUM.first || (major == MINIMUM.first && minor >= MINIMUM.second)
    }

    /** The refusal of a server running [version], older than [MINIMUM_VERSION]; its text names the version found. */
    fun tooOld(version: String): BitbucketError.Rejected {
        val shown = plainText(version).take(MAX_VERSION_LENGTH).ifEmpty { CoreAccountBundle.message("server.version.unknown") }
        return BitbucketError.Rejected(fieldErrors = mapOf(VERSION_FIELD to CoreAccountBundle.message("server.version.too.old", shown, MINIMUM_VERSION)))
    }

    /** The refusal asking for the user name, when the server does not say who a token belongs to. */
    fun userNameNeeded(): BitbucketError.Rejected =
        BitbucketError.Rejected(fieldErrors = mapOf(USER_NAME_FIELD to CoreAccountBundle.message("server.user.name.needed")))

    /** The text of a [tooOld] refusal, or null when [error] is not one. */
    fun tooOldMessage(error: BitbucketError): String? = localField(error, VERSION_FIELD)

    /** The text of a [userNameNeeded] refusal, or null when [error] is not one. */
    fun userNameNeededMessage(error: BitbucketError): String? = localField(error, USER_NAME_FIELD)

    private fun localField(error: BitbucketError, field: String): String? =
        (error as? BitbucketError.Rejected)?.takeIf { it.isLocalRefusal }?.fieldErrors?.get(field)

    private fun parts(version: String): Pair<Int, Int>? {
        val match = VERSION.matchEntire(version) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        return major to minor
    }
}
