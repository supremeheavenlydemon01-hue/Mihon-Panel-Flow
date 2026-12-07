package eu.kanade.tachiyomi.network

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.Connection
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.Route
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import kotlin.concurrent.thread

class CompanionSsrfGuardTest {

    @Test
    fun `isPublicInetAddress blocks non-public IPv4 and IPv6 ranges`() {
        val blocked = listOf(
            "0.0.0.0",
            "10.0.0.1",
            "100.64.0.1",
            "127.0.0.1",
            "169.254.169.254",
            "172.16.0.1",
            "192.0.0.1",
            "192.0.2.1",
            "192.88.99.1",
            "192.168.1.1",
            "198.18.0.1",
            "198.51.100.1",
            "203.0.113.1",
            "224.0.0.1",
            "240.0.0.1",
            "255.255.255.255",
            "::",
            "::1",
            "::ffff:127.0.0.1",
            "::ffff:169.254.169.254",
            "::10.0.0.1",
            "::ffff:0:192.168.1.1",
            "64:ff9b::10.0.0.1",
            "64:ff9b:1::1",
            "100::1",
            "fc00::1",
            "fd12:3456::1",
            "fe80::1",
            "fec0::1",
            "ff02::1",
            "2001::1",
            "2001:2::1",
            "2001:db8::1",
            "2002:0a00:0001::1",
            "3fff::1",
        )
        blocked.forEach { ip ->
            CompanionSsrfGuard.isPublicInetAddress(InetAddress.getByName(ip)) shouldBe false
        }

        val allowed = listOf(
            "1.1.1.1",
            "8.8.8.8",
            "93.184.216.34",
            "2606:4700:4700::1111",
            "2002:0808:0808::1",
            "::ffff:8.8.8.8",
        )
        allowed.forEach { ip ->
            CompanionSsrfGuard.isPublicInetAddress(InetAddress.getByName(ip)) shouldBe true
        }
    }

    @Test
    fun `isPublicHttpUriSyntax validates scheme, userinfo, local names, and IP literals`() {
        val disallowedUrls = listOf(
            "",
            "file:///etc/passwd",
            "ftp://example.com/a.jpg",
            "javascript:alert(1)",
            "https://user:pass@example.com/a.jpg",
            "http://localhost/a.jpg",
            "http://localhost./a.jpg",
            "http://api.localhost/a.jpg",
            "http://nas.local./a.jpg",
            "http://metadata.internal/a.jpg",
            "http://127.0.0.1:8080/a.jpg",
            "http://[::1]/a.jpg",
            "http://[::ffff:127.0.0.1]/a.jpg",
            "http://[fe80::1%25eth0]/a.jpg",
        )
        disallowedUrls.forEach { url ->
            CompanionSsrfGuard.isPublicHttpUriSyntax(url) shouldBe false
        }

        CompanionSsrfGuard.isPublicHttpUriSyntax("https://cdn.example.com/chapter/1.webp") shouldBe true
        CompanionSsrfGuard.isPublicHttpUriSyntax("http://images.example.org:8080/p.png") shouldBe true
    }

    @Test
    fun `GuardedDns activeOnly mode only blocks non-public results during active request guard`() = runTest {
        val mixedDns = Dns { listOf(InetAddress.getByName("127.0.0.1")) }
        val scopedDns = CompanionSsrfGuard.GuardedDns(mixedDns, activeOnly = true)

        scopedDns.lookup("lan.test").single().hostAddress shouldBe "127.0.0.1"

        CompanionSsrfGuard.withRequestGuard {
            withContext(Dispatchers.IO) {
                val _ = assertThrows<UnknownHostException> {
                    val _ = scopedDns.lookup("lan.test")
                }
            }
        }

        scopedDns.lookup("lan.test").single().hostAddress shouldBe "127.0.0.1"
    }

    @Test
    fun `GuardedDns rejects mixed public and private DNS records and empty answers`() {
        val mixedDns = CompanionSsrfGuard.GuardedDns(
            delegate = Dns {
                listOf(
                    InetAddress.getByName("8.8.8.8"),
                    InetAddress.getByName("10.0.0.5"),
                )
            },
            activeOnly = false,
        )
        val _ = assertThrows<UnknownHostException> {
            val _ = mixedDns.lookup("rebind.example.com")
        }

        val emptyDns = CompanionSsrfGuard.GuardedDns(
            delegate = Dns { emptyList() },
            activeOnly = false,
        )
        val _ = assertThrows<UnknownHostException> {
            val _ = emptyDns.lookup("empty.example.com")
        }
    }

    @Test
    fun `newCachelessCallWithProgress blocks loopback DNS when SsrfGuardedRequest is attached`() {
        val listener = object : CompanionSsrfGuard.SsrfGuardedRequest {
            override fun update(bytesRead: Long, contentLength: Long, done: Boolean) = Unit
        }
        val loopback = InetAddress.getByName("127.0.0.1")

        var serverThread: Thread? = null
        ServerSocket(0, 5, loopback).use { serverSocket ->
            val port = serverSocket.localPort
            serverThread = thread(start = true) {
                val _ = runCatching {
                    serverSocket.accept().use { clientSocket ->
                        val reader = clientSocket.getInputStream().bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val response = buildString {
                            append("HTTP/1.1 302 Found\r\n")
                            append("Location: http://127.0.0.1:$port/internal\r\n")
                            append("Content-Length: 0\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        clientSocket.getOutputStream().write(response.toByteArray())
                        clientSocket.getOutputStream().flush()
                    }
                }
            }

            val baseClient = OkHttpClient.Builder()
                .dns(CompanionSsrfGuard.GuardedDns(Dns { listOf(loopback) }, activeOnly = true))
                .addNetworkInterceptor(CompanionSsrfGuard.GuardedNetworkInterceptor(activeOnly = true))
                .build()

            val guardedCall = baseClient.newCachelessCallWithProgress(
                request = Request.Builder().url("http://public-name.example.com:$port/image.jpg").build(),
                listener = listener,
            )
            val _ = assertThrows<IOException> {
                guardedCall.execute().use { }
            }
        }
        serverThread?.join(500)
    }

    @Test
    fun `GuardedNetworkInterceptor blocks non-direct proxies, non-public sockets, and unsafe redirects`() {
        val interceptor = CompanionSsrfGuard.GuardedNetworkInterceptor(activeOnly = false)
        val publicIp = InetAddress.getByName("8.8.8.8")
        val privateIp = InetAddress.getByName("10.0.0.5")
        val baseRequest = Request.Builder().url("https://cdn.example.com/page/1.jpg").build()

        // Non-direct proxy must be rejected
        val proxyChain = mockNetworkChain(
            request = baseRequest,
            proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(publicIp, 8080)),
            routeIp = publicIp,
            socketIp = publicIp,
        )
        val _ = assertThrows<IOException> {
            val _ = interceptor.intercept(proxyChain)
        }

        // Non-public route address must be rejected
        val privateRouteChain = mockNetworkChain(
            request = baseRequest,
            proxy = Proxy.NO_PROXY,
            routeIp = privateIp,
            socketIp = publicIp,
        )
        val _ = assertThrows<IOException> {
            val _ = interceptor.intercept(privateRouteChain)
        }

        // Non-public connected socket address must be rejected
        val privateSocketChain = mockNetworkChain(
            request = baseRequest,
            proxy = Proxy.NO_PROXY,
            routeIp = publicIp,
            socketIp = privateIp,
        )
        val _ = assertThrows<IOException> {
            val _ = interceptor.intercept(privateSocketChain)
        }

        // Unsafe redirect Location (loopback / file://) must close response and throw
        val unsafeRedirectResponse = mockk<Response>(relaxed = true)
        val _ = every { unsafeRedirectResponse.isRedirect } returns true
        val _ = every { unsafeRedirectResponse.headers("Location") } returns listOf("http://127.0.0.1/admin")
        val unsafeRedirectChain = mockNetworkChain(
            request = baseRequest,
            proxy = Proxy.NO_PROXY,
            routeIp = publicIp,
            socketIp = publicIp,
            response = unsafeRedirectResponse,
        )
        val _ = assertThrows<IOException> {
            val _ = interceptor.intercept(unsafeRedirectChain)
        }
        verify { unsafeRedirectResponse.close() }

        // Public redirect target with public route and socket succeeds
        val safeRedirectResponse = Response.Builder()
            .request(baseRequest)
            .protocol(Protocol.HTTP_1_1)
            .code(302)
            .message("Found")
            .header("Location", "https://cdn2.example.com/page/1.jpg")
            .body(ByteArray(0).toResponseBody(null))
            .build()
        val safeRedirectChain = mockNetworkChain(
            request = baseRequest,
            proxy = Proxy.NO_PROXY,
            routeIp = publicIp,
            socketIp = publicIp,
            response = safeRedirectResponse,
        )
        interceptor.intercept(safeRedirectChain).use { result ->
            result.code shouldBe 302
        }
    }

    private fun mockNetworkChain(
        request: Request,
        proxy: Proxy,
        routeIp: InetAddress,
        socketIp: InetAddress,
        response: Response? = null,
    ): Interceptor.Chain {
        val route = mockk<Route>()
        val _ = every { route.proxy } returns proxy
        val _ = every { route.socketAddress } returns InetSocketAddress(routeIp, 443)

        val socket = mockk<Socket>()
        val _ = every { socket.inetAddress } returns socketIp

        val connection = mockk<Connection>()
        val _ = every { connection.route() } returns route
        val _ = every { connection.socket() } returns socket

        val chain = mockk<Interceptor.Chain>()
        val _ = every { chain.request() } returns request
        val _ = every { chain.connection() } returns connection
        if (response != null) {
            val _ = every { chain.proceed(request) } returns response
        }
        return chain
    }
}
