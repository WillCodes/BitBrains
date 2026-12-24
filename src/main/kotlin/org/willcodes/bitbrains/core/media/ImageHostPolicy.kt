package org.willcodes.bitbrains.core.media

import java.net.URI

/**
 * Which image URLs a caller lets [PublicImages] fetch. Every URL is checked against it before a request is sent,
 * redirect targets included, so a URL in Bitbucket's data cannot make the IDE contact a host the policy does not name.
 * Whatever a policy answers, [PublicImages] also applies [PublicAddressRules] to every URL.
 */
internal interface ImageHostPolicy {
    /**
     * A stable name, unique among policies. Cached results are kept per name: an image fetched or refused under one
     * policy is never answered under another, and each name has its own cache budget.
     */
    val name: String

    /** The most redirects followed for one image under this policy; the fetcher's own limit applies as well. */
    val maxRedirects: Int get() = Int.MAX_VALUE

    /** The URL as a URI when it may be fetched, otherwise null. */
    fun allowed(url: String): URI?

    companion object {
        private const val MAX_URL_LENGTH = 2048

        /** A policy named [name] that allows the URLs for which [allowed] returns a URI, following at most [maxRedirects]. */
        fun of(name: String, maxRedirects: Int = Int.MAX_VALUE, allowed: (url: String) -> URI?): ImageHostPolicy = object : ImageHostPolicy {
            override val name: String = name

            override val maxRedirects: Int = maxRedirects

            override fun allowed(url: String): URI? = allowed(url)
        }

        /**
         * A policy named [name] over URLs that pass [PublicAddressRules], have no fragment and at most 2048
         * characters, that accepts those for which [accepts] is true; it gets the host in lower case and the raw path.
         */
        fun https(name: String, maxRedirects: Int = Int.MAX_VALUE, accepts: (host: String, rawPath: String) -> Boolean): ImageHostPolicy =
            of(name, maxRedirects) { url -> publicUrl(url)?.takeIf { accepts(it.host.lowercase(), it.rawPath.orEmpty()) } }

        private fun publicUrl(url: String): URI? {
            if (url.isBlank() || url.length > MAX_URL_LENGTH) return null
            val uri = try {
                URI(url)
            } catch (_: Exception) {
                return null
            }
            if (uri.rawFragment != null) return null
            return uri.takeIf(PublicAddressRules::permits)
        }
    }
}

/**
 * The addresses [PublicImages] ever contacts, whatever a caller's policy allows: https only, no user information,
 * the default port only, an ASCII host name with at least one dot, and never an IP address (IPv4 or IPv6),
 * `localhost`, a `*.localhost` or a `*.local` name. So no policy can open a way to plain http, to other ports, or to
 * machines on the local network by address or local name.
 */
internal object PublicAddressRules {
    private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
    private val ALL_DIGITS_AND_DOTS = Regex("""[0-9.]+""")

    fun permits(uri: URI): Boolean {
        if (!uri.isAbsolute || uri.isOpaque || uri.scheme != "https") return false
        if (uri.rawUserInfo != null) return false
        if (uri.port != -1 && uri.port != 443) return false
        val host = uri.host ?: return false
        if (host.any { it.code > 127 }) return false
        val lower = host.lowercase().removeSuffix(".")
        if (lower.startsWith("[") || ':' in lower) return false
        if (IPV4.matches(lower) || ALL_DIGITS_AND_DOTS.matches(lower)) return false
        if ('.' !in lower) return false
        if (lower == "localhost" || lower.endsWith(".localhost") || lower.endsWith(".local")) return false
        return true
    }
}

/**
 * The hosts Bitbucket Cloud serves avatars from.
 *
 * - `secure.gravatar.com` and Atlassian's avatar hosts (`avatar-management--avatars.<region>.prod.public.atl-paas.net`)
 *   serve nothing but avatars.
 * - `bytebucket.org` also serves repository files, which anyone with a repository controls, so only its avatar address
 *   is allowed: exactly `/ravatar/` followed by an encoded `{uuid}` (Bitbucket serves avatars there by uuid).
 *   Repository files have longer paths, and repository names cannot contain braces.
 */
internal object AvatarHostPolicy : ImageHostPolicy {
    private val ATLASSIAN_AVATAR_HOST = Regex("""avatar-management--avatars\.[a-z0-9-]+\.prod\.public\.atl-paas\.net""")
    private val BYTEBUCKET_AVATAR_PATH = Regex("""/ravatar/%7[Bb][0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}%7[Dd]""")

    /** The largest avatar file fetched. */
    const val MAX_BYTES: Int = 512 * 1024

    override val name: String = "avatars"

    private val policy = ImageHostPolicy.https(name) { host, path ->
        when {
            host == "secure.gravatar.com" || ATLASSIAN_AVATAR_HOST.matches(host) -> true
            host == "bytebucket.org" -> BYTEBUCKET_AVATAR_PATH.matches(path)
            else -> false
        }
    }

    override fun allowed(url: String): URI? = policy.allowed(url)
}

/**
 * The policies for images on hosts other than Bitbucket's that the user chose to load.
 *
 * - [forImage]: for one image the user clicked. It allows that image's own host and nothing else, so loading "an image
 *   from" a host contacts that host only; a redirect to another host is not followed but reported
 *   ([MediaRefusal.REDIRECTS_ELSEWHERE]) for the user to approve, and the image is then fetched from the redirect's
 *   target under that target's own policy, with the redirects left.
 * - [ANY_HOST]: for the setting that loads all such images; it allows every address the [PublicAddressRules] allow,
 *   redirects to other hosts included.
 *
 * Both follow at most [MAX_REDIRECTS] redirects per image in all. The per-image policies share the name [NAME], so
 * they share one cache budget. This keeps cached results sound: such a policy depends only on the address fetched and
 * the redirects left, and both are part of the cache key.
 */
internal object ApprovedImageHosts {
    /** The shared name of the per-image policies. */
    const val NAME: String = "approved-images"

    /** The most redirects followed for one image, over all approvals together. */
    const val MAX_REDIRECTS: Int = 3

    private val PUBLIC = ImageHostPolicy.https(NAME) { _, _ -> true }

    /** The policy of the setting that loads every image from other hosts. */
    val ANY_HOST: ImageHostPolicy = ImageHostPolicy.https("any-host-images", MAX_REDIRECTS) { _, _ -> true }

    /**
     * The policy for the image at [url], allowing only its host and at most [redirectsLeft] redirects; null when [url]
     * is not an address that may be fetched at all.
     */
    fun forImage(url: String, redirectsLeft: Int = MAX_REDIRECTS): ImageHostPolicy? {
        val host = PUBLIC.allowed(url)?.host?.lowercase() ?: return null
        return ImageHostPolicy.https(NAME, redirectsLeft.coerceIn(0, MAX_REDIRECTS)) { candidate, _ -> candidate == host }
    }
}
