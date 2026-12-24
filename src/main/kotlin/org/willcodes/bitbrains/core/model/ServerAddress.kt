package org.willcodes.bitbrains.core.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/**
 * Which Bitbucket an account works with: Bitbucket Cloud, or one Bitbucket Data Center server.
 *
 * The text form ([asString], read back by [parse]) is `cloud` for Cloud and the server's base address
 * (`https://bitbucket.sample.test/bitbucket`) for a Data Center server; it never contains credentials.
 */
@Serializable(with = ServerAddressSerializer::class)
internal sealed interface ServerAddress {
    /** The text form, accepted by [parse]. */
    fun asString(): String

    /** Bitbucket Cloud, at its one fixed address. */
    data object Cloud : ServerAddress {
        override fun asString(): String = CLOUD_TEXT

        override fun toString(): String = "Bitbucket Cloud"
    }

    /**
     * A Bitbucket Data Center server, reached at [origin] (`scheme://host[:port]`, scheme and host in lower case,
     * no default port) under [contextPath] (empty, or `/`-prefixed segments without a trailing `/`).
     *
     * Built only through [dataCenter], so two addresses that differ only in letter case of the scheme or host, a
     * default port, a trailing `/`, a trailing dot after the host or the way an IPv6 literal is written are equal.
     */
    @ConsistentCopyVisibility
    data class DataCenter private constructor(val origin: String, val contextPath: String) : ServerAddress {
        /** The server's base address: [origin] followed by [contextPath]. */
        val baseUrl: String get() = origin + contextPath

        val isHttps: Boolean get() = origin.startsWith("https://")

        /** The host name, in lower case (an IPv6 literal keeps its brackets). */
        val host: String get() = URI(origin).host

        override fun asString(): String = baseUrl

        override fun toString(): String = baseUrl

        /**
         * True when [uri] may carry the account's token: the same scheme, host and port as [origin] (default ports
         * included, never another scheme, host or port), no user info, no fragment, and a path under one of
         * [TOKEN_PATHS] below [contextPath]. The path must not contain `;` (path parameters, which some servers
         * read as part of a segment) or a backslash, and no segment may be `.` or `..` or hide a `/` or `\` once
         * percent-decoded, however often it was encoded.
         */
        fun isOwnUrl(uri: URI): Boolean {
            if (!uri.isAbsolute || uri.isOpaque || uri.rawUserInfo != null || uri.rawFragment != null) return false
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
            val host = normalHost(uri.host) ?: return false
            if (originOf(scheme, host, uri.port) != origin) return false
            val path = uri.rawPath.orEmpty()
            if (';' in path || '\\' in path) return false
            if (path.split('/').any(::isUnsafeSegment)) return false
            return TOKEN_PATHS.any { path.startsWith(contextPath + it) }
        }

        companion object {
            /**
             * The paths below the context path where the token may go: the REST API only. Nothing else on the
             * server (web pages, avatars, attachments) receives the token unless it is named here.
             */
            val TOKEN_PATHS: List<String> = listOf("/rest/")

            internal fun create(origin: String, contextPath: String): DataCenter = DataCenter(origin, contextPath)
        }
    }

    /** Why a Data Center server address was refused. */
    enum class Problem {
        /** Not an absolute URL. */
        NOT_A_URL,

        /** The scheme is neither `https` nor `http`. */
        SCHEME,

        /** No host name, one with characters outside ASCII or an empty label, or an IPv6 literal with a zone or an IPv4 address inside. */
        NO_HOST,

        /** The host is Bitbucket Cloud's own (`bitbucket.org` or a name under it): that is Cloud, not a Data Center server. */
        CLOUD_HOST,

        /** User name or password written into the address. */
        USER_INFO,

        /** The address has a query string. */
        QUERY,

        /** The address has a fragment. */
        FRAGMENT,

        /** The port is outside 1 to 65535. */
        PORT,

        /** The path has an empty, `.` or `..` segment, or characters a context path does not use. */
        PATH,
    }

    companion object {
        private const val CLOUD_TEXT = "cloud"
        private val PATH_SEGMENT = Regex("""[A-Za-z0-9._~-]+""")

        /**
         * Checks [text] as the base address of a Data Center server: an absolute `https` or `http` URL with a host,
         * no user info, no query and no fragment, and an optional context path. Surrounding blanks and a trailing
         * `/` are ignored. Bitbucket Cloud's own hosts are refused ([Problem.CLOUD_HOST]). Returns null when the
         * address is acceptable.
         */
        fun problemOf(text: String): Problem? = checked(text).second

        /** The Data Center server at [text], normalised; null when [problemOf] finds a problem with it. */
        fun dataCenter(text: String): DataCenter? = checked(text).first

        /** Reads the text form written by [asString]; null for anything else. */
        fun parse(text: String): ServerAddress? = if (text == CLOUD_TEXT) Cloud else dataCenter(text)

        private fun checked(text: String): Pair<DataCenter?, Problem?> {
            val trimmed = text.trim()
            val uri = try {
                URI(trimmed)
            } catch (_: URISyntaxException) {
                return null to Problem.NOT_A_URL
            }
            if (!uri.isAbsolute || uri.isOpaque) return null to Problem.NOT_A_URL
            val scheme = uri.scheme.lowercase(Locale.ROOT)
            if (scheme != "https" && scheme != "http") return null to Problem.SCHEME
            if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) return null to Problem.USER_INFO
            val host = normalHost(uri.host) ?: return null to Problem.NO_HOST
            if (isCloudHost(host)) return null to Problem.CLOUD_HOST
            if (uri.rawQuery != null || trimmed.contains('?')) return null to Problem.QUERY
            if (uri.rawFragment != null || trimmed.contains('#')) return null to Problem.FRAGMENT
            if (uri.port != -1 && uri.port !in 1..65535) return null to Problem.PORT
            val path = uri.rawPath.orEmpty().removeSuffix("/")
            val segments = if (path.isEmpty()) emptyList() else path.removePrefix("/").split('/')
            if (!path.startsWith("/") && path.isNotEmpty()) return null to Problem.PATH
            if (segments.any { !PATH_SEGMENT.matches(it) || it == "." || it == ".." }) return null to Problem.PATH
            val origin = originOf(scheme, host, uri.port)
            return DataCenter.create(origin, path) to null
        }

        private fun originOf(scheme: String, host: String, port: Int): String {
            val defaultPort = if (scheme == "https") 443 else 80
            return if (port == -1 || port == defaultPort) "$scheme://$host" else "$scheme://$host:$port"
        }

        private fun isAscii(text: String): Boolean = text.all { it.code in 33..126 }

        private val IPV6_TEXT = Regex("""[0-9a-f:.]+""")

        private const val CLOUD_DOMAIN = "bitbucket.org"

        /**
         * True when [host] (already normalised: ASCII lower case, no trailing dot) is Bitbucket Cloud's domain or a
         * name under it, such as its API host. The one rule for telling a Cloud host from a server's.
         */
        fun isCloudHost(host: String): Boolean = host == CLOUD_DOMAIN || host.endsWith(".$CLOUD_DOMAIN")

        /**
         * The canonical form of a host as java.net.URI reports it, or null when it is not usable: ASCII lower case,
         * one trailing dot (the DNS root) removed, and an IPv6 literal written in its shortest standard form. Empty
         * labels and IPv6 zone ids are refused.
         */
        private fun normalHost(raw: String?): String? {
            val host = raw?.takeIf { it.isNotEmpty() && isAscii(it) }?.lowercase(Locale.ROOT) ?: return null
            if (host.startsWith("[")) {
                val literal = host.removePrefix("[").removeSuffix("]").takeIf { host.endsWith("]") && IPV6_TEXT.matches(it) && ':' in it } ?: return null
                // A literal containing ':' is only parsed, never looked up.
                val address = try {
                    java.net.InetAddress.getByName(literal) as? java.net.Inet6Address
                } catch (_: java.net.UnknownHostException) {
                    null
                } ?: return null
                return "[" + shortIpv6(address.address) + "]"
            }
            val name = host.removeSuffix(".")
            if (name.isEmpty() || name.startsWith(".") || name.endsWith(".") || ".." in name) return null
            return name
        }

        /** The 16 bytes of an IPv6 address in the shortest standard text form (lower case, longest zero run as `::`). */
        private fun shortIpv6(bytes: ByteArray): String {
            val groups = IntArray(8) { ((bytes[2 * it].toInt() and 0xff) shl 8) or (bytes[2 * it + 1].toInt() and 0xff) }
            var bestStart = -1
            var bestLength = 1
            var i = 0
            while (i < 8) {
                if (groups[i] == 0) {
                    var j = i
                    while (j < 8 && groups[j] == 0) j++
                    if (j - i > bestLength) {
                        bestStart = i
                        bestLength = j - i
                    }
                    i = j
                } else {
                    i++
                }
            }
            val hex = groups.map { Integer.toHexString(it) }
            if (bestStart < 0) return hex.joinToString(":")
            return hex.subList(0, bestStart).joinToString(":") + "::" + hex.subList(bestStart + bestLength, 8).joinToString(":")
        }

        /** True when [raw] is, or decodes to, `.` or `..`, or decodes to text with a `/`, `\` or `;` in it. */
        private fun isUnsafeSegment(raw: String): Boolean {
            var text = raw
            repeat(MAX_DECODINGS) {
                if (text == "." || text == ".." || text.any { it == '/' || it == '\\' || it == ';' }) return true
                if ('%' !in text) return false
                text = percentDecoded(text) ?: return true
            }
            return true
        }

        private const val MAX_DECODINGS = 4

        private fun hexValue(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        /** [text] with its `%XX` escapes decoded as UTF-8; null when an escape is malformed. */
        private fun percentDecoded(text: String): String? {
            val bytes = java.io.ByteArrayOutputStream()
            var i = 0
            while (i < text.length) {
                val c = text[i]
                if (c == '%') {
                    if (i + 2 >= text.length) return null
                    val high = hexValue(text[i + 1])
                    val low = hexValue(text[i + 2])
                    if (high < 0 || low < 0) return null
                    bytes.write(high * 16 + low)
                    i += 3
                } else {
                    bytes.write(c.toString().toByteArray(Charsets.UTF_8))
                    i++
                }
            }
            return bytes.toString(Charsets.UTF_8)
        }
    }
}

/** Writes a [ServerAddress] as its text form. */
internal object ServerAddressSerializer : KSerializer<ServerAddress> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("org.willcodes.bitbrains.ServerAddress", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: ServerAddress) = encoder.encodeString(value.asString())

    override fun deserialize(decoder: Decoder): ServerAddress =
        ServerAddress.parse(decoder.decodeString()) ?: throw SerializationException("Not a server address")
}
