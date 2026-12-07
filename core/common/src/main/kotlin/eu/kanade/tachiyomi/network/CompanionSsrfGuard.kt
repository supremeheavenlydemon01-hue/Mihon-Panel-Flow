package eu.kanade.tachiyomi.network

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger

object CompanionSsrfGuard {

    /**
     * Marker interface attached to [ProgressListener] (e.g. a [Page] subclass) so
     * [newCachelessCallWithProgress] enforces socket-level DNS and redirect SSRF checks
     * unconditionally without altering extension parsers, cookies, or headers.
     */
    interface SsrfGuardedRequest : ProgressListener

    val activeGuardDepth = AtomicInteger(0)

    fun isEnforcementActive(): Boolean = activeGuardDepth.get() > 0

    suspend inline fun <T> withRequestGuard(crossinline block: suspend () -> T): T {
        val _ = activeGuardDepth.incrementAndGet()
        return try {
            block()
        } finally {
            val _ = activeGuardDepth.decrementAndGet()
        }
    }

    inline fun <T> withBlockingRequestGuard(block: () -> T): T {
        val _ = activeGuardDepth.incrementAndGet()
        return try {
            block()
        } finally {
            val _ = activeGuardDepth.decrementAndGet()
        }
    }

    class GuardedDns(
        private val delegate: Dns,
        private val activeOnly: Boolean = false,
    ) : Dns {
        fun delegateDns(): Dns = delegate

        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = delegate.lookup(hostname)
            if (activeOnly && !isEnforcementActive()) {
                return addresses
            }
            if (addresses.isEmpty()) {
                throw UnknownHostException("No DNS results for $hostname")
            }
            val unsafe = addresses.firstOrNull { !isPublicInetAddress(it) }
            if (unsafe != null) {
                throw UnknownHostException("Blocked non-public address for $hostname")
            }
            return addresses
        }
    }

    class GuardedNetworkInterceptor(
        private val activeOnly: Boolean = false,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            if (activeOnly && !isEnforcementActive()) {
                return chain.proceed(request)
            }
            if (!isPublicHttpUrlSyntax(request.url)) {
                throw IOException("Blocked disallowed request URL scheme or literal host")
            }

            val connection = chain.connection()
                ?: throw IOException("Missing underlying connection for SSRF validation")
            val route = connection.route()
            if (route.proxy.type() != Proxy.Type.DIRECT) {
                throw IOException("Blocked non-direct proxy connection in SSRF-guarded fetch")
            }

            val routeAddress = (route.socketAddress as? InetSocketAddress)?.address
                ?: throw IOException("Missing remote socket address for SSRF validation")
            if (!isPublicInetAddress(routeAddress)) {
                throw IOException("Blocked connection to non-public route IP")
            }

            val socketAddress = connection.socket().inetAddress
                ?: throw IOException("Missing connected socket address for SSRF validation")
            if (!isPublicInetAddress(socketAddress)) {
                throw IOException("Blocked connection to non-public socket IP")
            }

            val response = chain.proceed(request)
            if (response.isRedirect) {
                val locations = response.headers("Location")
                for (location in locations) {
                    if (location.isBlank()) continue
                    val resolved = request.url.resolve(location)
                    if (resolved == null || !isPublicHttpUrlSyntax(resolved)) {
                        response.close()
                        throw IOException("Blocked redirect to disallowed URL")
                    }
                }
            }
            return response
        }
    }

    fun isPublicHttpUrlSyntax(url: HttpUrl): Boolean {
        val scheme = url.scheme.lowercase()
        if (scheme != "http" && scheme != "https") return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        val host = url.host.trim().trimEnd('.')
        if (host.isEmpty()) return false
        if (
            host.equals("localhost", ignoreCase = true) ||
            host.endsWith(".localhost", ignoreCase = true) ||
            host.equals("local", ignoreCase = true) ||
            host.endsWith(".local", ignoreCase = true) ||
            host.equals("internal", ignoreCase = true) ||
            host.endsWith(".internal", ignoreCase = true)
        ) {
            return false
        }
        return !isIpLiteralNonPublic(host)
    }

    fun isPublicHttpUriSyntax(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val parsed = trimmed.toHttpUrlOrNull() ?: return false
        return isPublicHttpUrlSyntax(parsed)
    }

    private fun isIpLiteralNonPublic(host: String): Boolean {
        val cleaned = host.trim('[', ']').trimEnd('.')
        if (cleaned.isEmpty()) return true
        if (cleaned.contains('%')) return true
        if (cleaned.all { it.isDigit() || it == '.' }) {
            val parts = cleaned.split('.')
            if (parts.size != 4) return true
            val octets = parts.map { part ->
                if (part.isEmpty() || part.length > 3) return true
                part.toIntOrNull()?.takeIf { it in 0..255 } ?: return true
            }
            return !isPublicIpv4(
                octets[0].toByte(),
                octets[1].toByte(),
                octets[2].toByte(),
                octets[3].toByte(),
            )
        }
        if (cleaned.contains(':')) {
            val parsed = runCatching { InetAddress.getByName(cleaned) }.getOrNull() ?: return true
            return !isPublicInetAddress(parsed)
        }
        return false
    }

    fun isPublicInetAddress(addr: InetAddress): Boolean {
        if (
            addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return false
        }

        val bytes = addr.address
        return when (bytes.size) {
            4 -> isPublicIpv4(bytes[0], bytes[1], bytes[2], bytes[3])
            16 -> isPublicIpv6(bytes)
            else -> false
        }
    }

    private fun isPublicIpv4(a: Byte, b: Byte, c: Byte, d: Byte): Boolean {
        val b0 = a.toInt() and 0xFF
        val b1 = b.toInt() and 0xFF
        val b2 = c.toInt() and 0xFF
        val b3 = d.toInt() and 0xFF

        if (b0 == 0) return false // 0.0.0.0/8 "this network"
        if (b0 == 10) return false // 10.0.0.0/8 private
        if (b0 == 100 && b1 in 64..127) return false // 100.64.0.0/10 CGNAT
        if (b0 == 127) return false // 127.0.0.0/8 loopback
        if (b0 == 169 && b1 == 254) return false // 169.254.0.0/16 link-local / metadata
        if (b0 == 172 && b1 in 16..31) return false // 172.16.0.0/12 private
        if (b0 == 192 && b1 == 0 && b2 == 0) return false // 192.0.0.0/24 IETF protocol
        if (b0 == 192 && b1 == 0 && b2 == 2) return false // 192.0.2.0/24 TEST-NET-1
        if (b0 == 192 && b1 == 88 && b2 == 99) return false // 192.88.99.0/24 6to4 relay
        if (b0 == 192 && b1 == 168) return false // 192.168.0.0/16 private
        if (b0 == 198 && b1 in 18..19) return false // 198.18.0.0/15 benchmarking
        if (b0 == 198 && b1 == 51 && b2 == 100) return false // 198.51.100.0/24 TEST-NET-2
        if (b0 == 203 && b1 == 0 && b2 == 113) return false // 203.0.113.0/24 TEST-NET-3
        if (b0 >= 224) return false // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved + broadcast
        if (b0 == 255 && b1 == 255 && b2 == 255 && b3 == 255) return false
        return true
    }

    private fun isPublicIpv6(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false

        // ::/128 (unspecified) and ::1/128 (loopback)
        val first15Zero = (0 until 15).all { bytes[it].toInt() == 0 }
        val last = bytes[15].toInt() and 0xFF
        if (first15Zero && (last == 0 || last == 1)) return false

        // ::/96 IPv4-compatible and ::ffff:0:0/96 IPv4-mapped IPv6
        val first10Zero = (0 until 10).all { bytes[it].toInt() == 0 }
        val b10 = bytes[10].toInt() and 0xFF
        val b11 = bytes[11].toInt() and 0xFF
        if (first10Zero && ((b10 == 0 && b11 == 0) || (b10 == 0xFF && b11 == 0xFF))) {
            return isPublicIpv4(bytes[12], bytes[13], bytes[14], bytes[15])
        }

        // ::ffff:0:0:0/96 IPv4-translated (RFC 2765)
        val first8Zero = (0 until 8).all { bytes[it].toInt() == 0 }
        val b8 = bytes[8].toInt() and 0xFF
        val b9 = bytes[9].toInt() and 0xFF
        if (first8Zero && b8 == 0xFF && b9 == 0xFF && b10 == 0 && b11 == 0) {
            return isPublicIpv4(bytes[12], bytes[13], bytes[14], bytes[15])
        }

        val w0 = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
        val w1 = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        val w2 = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)

        // 64:ff9b::/96 and 64:ff9b:1::/48 (NAT64)
        if (w0 == 0x0064 && w1 == 0xFF9B && (w2 == 0x0000 || w2 == 0x0001)) return false
        // 100::/64 (discard-only)
        if (w0 == 0x0100 && w1 == 0x0000 && w2 == 0x0000 && ((bytes[6].toInt() == 0) && (bytes[7].toInt() == 0))) {
            return false
        }
        // fc00::/7 (Unique local address)
        if ((bytes[0].toInt() and 0xFE) == 0xFC) return false
        // fe80::/10 (Link-local) and fec0::/10 (Deprecated site-local)
        val isFe = (bytes[0].toInt() and 0xFF) == 0xFE
        val subRange = bytes[1].toInt() and 0xC0
        if (isFe && (subRange == 0x80 || subRange == 0xC0)) {
            return false
        }
        // ff00::/8 (Multicast)
        if ((bytes[0].toInt() and 0xFF) == 0xFF) return false

        // Require IANA global unicast range (2000::/3) for all remaining IPv6 addresses
        if ((bytes[0].toInt() and 0xE0) != 0x20) return false

        // 2001::/32 (Teredo), 2001:2::/48 (benchmarking), 2001:10::/28 & 2001:20::/28 (ORCHID),
        // 2001:db8::/32 (documentation)
        if (w0 == 0x2001 && (w1 == 0x0000 || w1 == 0x0002 || w1 in 0x0010..0x002F || w1 == 0x0DB8)) {
            return false
        }
        // 2002::/16 (6to4 embeds IPv4 in bytes 2..5)
        if (w0 == 0x2002) {
            return isPublicIpv4(bytes[2], bytes[3], bytes[4], bytes[5])
        }
        // 3fff::/20 (documentation RFC 9637)
        if (w0 == 0x3FFF && (w1 and 0xF000) == 0x0000) return false

        return true
    }
}
