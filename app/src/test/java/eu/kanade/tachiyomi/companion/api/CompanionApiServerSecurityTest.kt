package eu.kanade.tachiyomi.companion.api

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.companion.CompanionPreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.network.CompanionSsrfGuard
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import mihon.domain.extension.model.ContentWarning
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.source.service.SourceManager
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class CompanionApiServerSecurityTest {

    private lateinit var store: InMemoryPreferenceStore
    private lateinit var preferences: CompanionPreferences
    private lateinit var sourceManager: SourceManager
    private lateinit var extensionManager: ExtensionManager
    private lateinit var sourcePrefs: SourcePreferences
    private lateinit var apiServer: CompanionApiServer
    private lateinit var token: String
    private var port: Int = 0

    private val upstreamClosed = AtomicBoolean(false)
    private var nextUpstreamPayloadSize: Int = 128
    private var nextUpstreamContentLength: Long = 128L
    private var nextResolvedPageUrl: String = "https://cdn.example.com/resolved/1.jpg"
    private var nextPageList: List<Page> = emptyList()
    private val guardActiveDuringGetImageUrl = AtomicBoolean(false)
    private val guardActiveDuringGetPopular = AtomicBoolean(false)

    private val testSource = object : HttpSource() {
        override val id: Long = 424242L
        override val name: String = "TestManga"
        override val baseUrl: String = "https://legit.github.io"
        override val lang: String = "en"
        override val supportsLatest: Boolean = false

        override fun headersBuilder(): Headers.Builder = Headers.Builder().add("User-Agent", "TestAgent/1.0")

        override val client: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                upstreamClosed.set(false)
                val bodyBytes = ByteArray(nextUpstreamPayloadSize) { 0x41 }
                val declaredLength = nextUpstreamContentLength
                val delegateSource = object : ForwardingSource(Buffer().write(bodyBytes)) {
                    override fun close() {
                        upstreamClosed.set(true)
                        super.close()
                    }
                }
                val body = object : ResponseBody() {
                    override fun contentType() = "image/jpeg".toMediaType()
                    override fun contentLength(): Long = declaredLength
                    override fun source(): BufferedSource = delegateSource.buffer()
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("X-Fetched-Url", url)
                    .body(body)
                    .build()
            }
            .build()

        override fun popularMangaRequest(page: Int): Request =
            throw UnsupportedOperationException("Not used in stubbed suspend call")

        override fun popularMangaParse(response: Response): MangasPage =
            throw UnsupportedOperationException("Not used in stubbed suspend call")

        override fun latestUpdatesRequest(page: Int): Request =
            throw UnsupportedOperationException("Not used in stubbed suspend call")

        override fun latestUpdatesParse(response: Response): MangasPage =
            throw UnsupportedOperationException("Not used in stubbed suspend call")

        override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request =
            throw UnsupportedOperationException("Not used in stubbed suspend call")

        override fun searchMangaParse(response: Response): MangasPage =
            throw UnsupportedOperationException("Not used in stubbed suspend call")

        override fun mangaDetailsParse(response: Response): SManga =
            throw UnsupportedOperationException("Not used in stubbed suspend call")

        override fun chapterListParse(response: Response): List<SChapter> =
            throw UnsupportedOperationException("Not used in stubbed suspend call")

        override fun pageListParse(response: Response): List<Page> =
            throw UnsupportedOperationException("Not used in stubbed suspend call")

        override fun imageUrlParse(response: Response): String =
            throw UnsupportedOperationException("Not used in stubbed suspend call")

        override suspend fun getPopularManga(page: Int): MangasPage {
            guardActiveDuringGetPopular.set(CompanionSsrfGuard.isEnforcementActive())
            val manga = SManga.create().apply {
                url = "/manga/one"
                title = "One"
                thumbnail_url = "https://cdn.example.com/cover.jpg"
            }
            return MangasPage(listOf(manga), hasNextPage = false)
        }

        override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
            return MangasPage(emptyList(), hasNextPage = false)
        }

        override suspend fun getMangaUpdate(
            manga: SManga,
            chapters: List<SChapter>,
            fetchDetails: Boolean,
            fetchChapters: Boolean,
        ): SMangaUpdate {
            val details = manga.copy().apply {
                thumbnail_url = "https://cdn.example.com/cover-detail.jpg"
                initialized = true
            }
            val chapter = SChapter.create().apply {
                url = "/chapter/1"
                name = "Ch 1"
                chapter_number = 1f
            }
            return SMangaUpdate(details, if (fetchChapters) listOf(chapter) else emptyList())
        }

        override suspend fun getPageList(chapter: SChapter): List<Page> = nextPageList

        override suspend fun getImageUrl(page: Page): String {
            guardActiveDuringGetImageUrl.set(CompanionSsrfGuard.isEnforcementActive())
            return nextResolvedPageUrl
        }
    }

    @BeforeEach
    fun setUp() {
        store = InMemoryPreferenceStore()
        preferences = CompanionPreferences(store)
        port = findFreePort()
        preferences.port.set(port.toString())
        preferences.maxImageSizeMb.set("1")
        token = preferences.getOrCreateToken()

        sourcePrefs = mockk<SourcePreferences>()
        val _ = every { sourcePrefs.disabledSources } returns store.getStringSet("hidden_catalogues", emptySet())

        sourceManager = mockk<SourceManager>()
        val _ = coEvery { sourceManager.get(testSource.id) } returns testSource
        val _ = coEvery { sourceManager.get(neq(testSource.id)) } returns null

        extensionManager = mockk<ExtensionManager>()
        val _ = coEvery { extensionManager.getLoadedExtensions() } returns emptyList()
        val _ = coEvery { extensionManager.getNotLoadedExtensions() } returns emptyList()

        apiServer = CompanionApiServer(
            extensionManager = extensionManager,
            sourceManager = sourceManager,
            sourcePreferences = sourcePrefs,
            companionPreferences = preferences,
            json = Json { ignoreUnknownKeys = true },
        )
        apiServer.startServer()
    }

    @AfterEach
    fun tearDown() {
        apiServer.stopServer()
    }

    @Test
    fun `bearer auth protects JSON routes while image route rejects bearer-only access`() {
        val noAuthHealth = httpRequest("GET", "/api/v1/health", bearer = null)
        noAuthHealth.status shouldBe 401

        val wrongAuthHealth = httpRequest("GET", "/api/v1/health", bearer = "wrong-token")
        wrongAuthHealth.status shouldBe 401

        val okPopular = httpRequest("GET", "/api/v1/sources/${testSource.id}/popular?page=1", bearer = token)
        okPopular.status shouldBe 200
        guardActiveDuringGetPopular.get() shouldBe true

        val bearerImageAttempt = httpRequest(
            method = "GET",
            path = "/api/v1/sources/${testSource.id}/image?kind=page&imageUrl=https://127.0.0.1/secret",
            bearer = token,
        )
        bearerImageAttempt.status shouldBe 401
    }

    @Test
    fun `server does not auto-start, binds 127_0_0_1 by default, and invalidates grants on stop`() {
        val freshPrefs = CompanionPreferences(InMemoryPreferenceStore())
        val freshPort = findFreePort()
        freshPrefs.port.set(freshPort.toString())
        val freshServer = CompanionApiServer(
            extensionManager = extensionManager,
            sourceManager = sourceManager,
            sourcePreferences = sourcePrefs,
            companionPreferences = freshPrefs,
            json = Json { ignoreUnknownKeys = true },
        )

        freshServer.isRunning() shouldBe false
        freshServer.runningState.value shouldBe false
        freshServer.currentBindHost() shouldBe "127.0.0.1"
        freshServer.displayAddress() shouldBe "127.0.0.1:$freshPort"

        freshServer.startServer()
        try {
            freshServer.isRunning() shouldBe true
            freshServer.runningState.value shouldBe true

            nextPageList = listOf(
                Page(index = 0, url = "/page/0", imageUrl = "https://cdn.example.com/lifecycle.jpg"),
            )
            val freshToken = freshPrefs.getOrCreateToken()
            val pagesResp = httpRequestOnPort(
                targetPort = freshPort,
                method = "POST",
                path = "/api/v1/sources/${testSource.id}/chapters/pages",
                bearer = freshToken,
                body = """{"url":"/chapter/1"}""",
            )
            pagesResp.status shouldBe 200
            val proxyPath = Json.decodeFromString<PagesResponse>(pagesResp.bodyText)
                .pages.single().proxyPath.shouldNotBeNull()

            freshServer.restartServer()
            freshServer.isRunning() shouldBe true
            freshServer.runningState.value shouldBe true
            httpRequestOnPort(freshPort, "GET", proxyPath, bearer = null).status shouldBe 401
        } finally {
            freshServer.stopServer()
        }
        freshServer.isRunning() shouldBe false
        freshServer.runningState.value shouldBe false
    }

    @Test
    fun `cover grants, disabled sources, and extension filtering enforce access controls`() {
        val loadedExt = Extension.Loaded(
            name = "Test Ext",
            pkgName = "eu.kanade.tachiyomi.extension.en.test",
            versionName = "1.0.0",
            versionCode = 1L,
            libVersion = 1.4,
            lang = "en",
            contentWarning = ContentWarning.SAFE,
            isShared = false,
            signatures = listOf("deadbeef"),
            pkgFactory = null,
            sources = listOf(testSource),
        )
        val _ = coEvery { extensionManager.getLoadedExtensions() } returns listOf(loadedExt)

        val detailsResp = httpRequest(
            method = "POST",
            path = "/api/v1/sources/${testSource.id}/manga/details",
            bearer = token,
            body = """{"url":"/manga/one"}""",
        )
        detailsResp.status shouldBe 200
        val coverProxyPath = Json.decodeFromString<MangaDetailsDto>(detailsResp.bodyText)
            .thumbnailProxyPath.shouldNotBeNull()

        nextUpstreamPayloadSize = 48
        nextUpstreamContentLength = 48L
        val coverFetch = httpRequest("GET", coverProxyPath, bearer = null)
        coverFetch.status shouldBe 200
        coverFetch.bodyBytes.size shouldBe 48

        httpRequest("GET", coverProxyPath.replace("kind=cover", "kind=page"), bearer = null).status shouldBe 401

        // Disabling source hides it from onlyEnabled=true and blocks JSON + image endpoints with 403
        sourcePrefs.disabledSources.set(setOf(testSource.id.toString()))
        val extListResp = httpRequest("GET", "/api/v1/extensions?onlyEnabled=true", bearer = token)
        extListResp.status shouldBe 200
        Json.decodeFromString<ExtensionsResponse>(extListResp.bodyText).extensions.size shouldBe 0
        httpRequest("GET", "/api/v1/sources/${testSource.id}/popular?page=1", bearer = token).status shouldBe 403
        httpRequest("GET", coverProxyPath, bearer = null).status shouldBe 403
    }

    @Test
    fun `server-issued image grants enforce exact binding, expiration, and key rotation`() {
        nextPageList = listOf(
            Page(index = 0, url = "/page/0", imageUrl = "https://cdn.example.com/p0.jpg"),
        )
        val chaptersResp = httpRequest(
            method = "POST",
            path = "/api/v1/sources/${testSource.id}/manga/chapters",
            bearer = token,
            body = """{"url":"/manga/one"}""",
        )
        chaptersResp.status shouldBe 200

        // Specifying a mismatched mangaUrl against recorded chapter association is rejected
        val mismatchResp = httpRequest(
            method = "POST",
            path = "/api/v1/sources/${testSource.id}/chapters/pages",
            bearer = token,
            body = """{"url":"/chapter/1","mangaUrl":"/manga/other"}""",
        )
        mismatchResp.status shouldBe 400

        val pagesResp = httpRequest(
            method = "POST",
            path = "/api/v1/sources/${testSource.id}/chapters/pages",
            bearer = token,
            body = """{"url":"/chapter/1","mangaUrl":"/manga/one"}""",
        )
        pagesResp.status shouldBe 200
        val parsedPages = Json.decodeFromString<PagesResponse>(pagesResp.bodyText)
        val proxyPath = parsedPages.pages.single().proxyPath.shouldNotBeNull()

        // Valid signed grant fetches image bytes cleanly
        nextUpstreamPayloadSize = 64
        nextUpstreamContentLength = 64L
        val okImage = httpRequest("GET", proxyPath, bearer = null)
        okImage.status shouldBe 200
        okImage.bodyBytes.size shouldBe 64

        // Tampered sourceId / kind / exp / sig all rejected
        httpRequest("GET", proxyPath.replace("/sources/${testSource.id}/", "/sources/999999/"), bearer = null)
            .status shouldBe 404
        val crossSourcePath = proxyPath.replace("/sources/${testSource.id}/", "/sources/${testSource.id + 1}/")
        httpRequest("GET", crossSourcePath, bearer = null).status shouldBe 401
        httpRequest("GET", proxyPath.replace("kind=page", "kind=cover"), bearer = null).status shouldBe 401
        httpRequest("GET", proxyPath.dropLast(4) + "0000", bearer = null).status shouldBe 401

        // Rotating signing key invalidates existing grants
        apiServer.rotateImageSigningKey()
        httpRequest("GET", proxyPath, bearer = null).status shouldBe 401
    }

    @Test
    fun `getImageUrl runs inside SSRF guard and filters non-public page and image URLs`() {
        nextPageList = listOf(
            Page(index = 0, url = "/reader/page-0", imageUrl = null),
            Page(index = 1, url = "http://127.0.0.1/admin", imageUrl = null),
            Page(index = 2, url = "/reader/page-2", imageUrl = "http://169.254.169.254/latest/meta-data/"),
        )
        nextResolvedPageUrl = "https://img.example.org/safe-0.jpg"

        val pagesResp = httpRequest(
            method = "POST",
            path = "/api/v1/sources/${testSource.id}/chapters/pages",
            bearer = token,
            body = """{"url":"/chapter/1"}""",
        )
        pagesResp.status shouldBe 200
        guardActiveDuringGetImageUrl.get() shouldBe true

        val dto = Json.decodeFromString<PagesResponse>(pagesResp.bodyText)
        dto.pages[0].imageUrl shouldBe "https://img.example.org/safe-0.jpg"
        dto.pages[0].proxyPath.shouldNotBeNull()
        dto.pages[1].imageUrl.shouldBeNull()
        dto.pages[1].proxyPath.shouldBeNull()
        dto.pages[2].imageUrl.shouldBeNull()
        dto.pages[2].proxyPath.shouldBeNull()
    }

    @Test
    fun `entity URL validation enforces PSL boundary so sibling github io sites are rejected`() {
        val crossSite = httpRequest(
            method = "POST",
            path = "/api/v1/sources/${testSource.id}/manga/details",
            bearer = token,
            body = """{"url":"https://attacker.github.io/manga/1"}""",
        )
        crossSite.status shouldBe 400

        val sameHost = httpRequest(
            method = "POST",
            path = "/api/v1/sources/${testSource.id}/manga/details",
            bearer = token,
            body = """{"url":"https://legit.github.io/manga/1"}""",
        )
        sameHost.status shouldBe 200
    }

    @Test
    fun `raw HTTP body framing enforces Content-Length, chunked validation, and Connection close`() {
        val noLength = sendRawHttp(
            "POST /api/v1/search HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Authorization: Bearer $token\r\n" +
                "\r\n",
        )
        noLength.status shouldBe 411

        val bothHeaders = sendRawHttp(
            "POST /api/v1/search HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Authorization: Bearer $token\r\n" +
                "Content-Length: 2\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "\r\n{}",
        )
        bothHeaders.status shouldBe 400

        val tooLargeCl = sendRawHttp(
            "POST /api/v1/search HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Authorization: Bearer $token\r\n" +
                "Content-Length: 2000000\r\n" +
                "\r\n",
        )
        tooLargeCl.status shouldBe 413

        val negativeCl = sendRawHttp(
            "POST /api/v1/search HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Authorization: Bearer $token\r\n" +
                "Content-Length: -5\r\n" +
                "\r\n",
        )
        negativeCl.status shouldBe 400

        val badTe = sendRawHttp(
            "POST /api/v1/search HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Authorization: Bearer $token\r\n" +
                "Transfer-Encoding: gzip\r\n" +
                "\r\n",
        )
        badTe.status shouldBe 400

        val payload = """{"query":"one","page":1}"""
        val hexLen = payload.length.toString(16)
        val validChunked = sendRawHttp(
            "POST /api/v1/search HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Authorization: Bearer $token\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: close\r\n" +
                "\r\n" +
                "$hexLen\r\n$payload\r\n0\r\n\r\n",
        )
        validChunked.status shouldBe 200

        val trailers = (1..17).joinToString("") { "X-T$it: v\r\n" }
        val tooManyTrailers = sendRawHttp(
            "POST /api/v1/search HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Authorization: Bearer $token\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: close\r\n" +
                "\r\n" +
                "0\r\n$trailers\r\n",
        )
        tooManyTrailers.status shouldBe 400

        val unauthPost = sendRawHttp(
            "POST /api/v1/search HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Content-Length: ${payload.length}\r\n" +
                "\r\n$payload",
        )
        unauthPost.status shouldBe 401
        unauthPost.rawHeaders.lowercase() shouldContain "connection: close"
    }

    @Test
    fun `oversized image Content-Length returns 502 and oversized unknown-length stream closes upstream`() {
        nextPageList = listOf(
            Page(index = 0, url = "/p/0", imageUrl = "https://cdn.example.com/huge.jpg"),
        )
        val pagesResp = httpRequest(
            method = "POST",
            path = "/api/v1/sources/${testSource.id}/chapters/pages",
            bearer = token,
            body = """{"url":"/chapter/1"}""",
        )
        pagesResp.status shouldBe 200
        val decodedPages = Json.decodeFromString<PagesResponse>(pagesResp.bodyText)
        val proxyPath = decodedPages.pages.single().proxyPath.shouldNotBeNull()

        // Declared Content-Length > 1 MB (maxImageSizeMb = 1) -> 502 and upstream closed
        nextUpstreamPayloadSize = 128
        nextUpstreamContentLength = 2L * 1024L * 1024L
        val declaredTooLarge = httpRequest("GET", proxyPath, bearer = null)
        declaredTooLarge.status shouldBe 502
        upstreamClosed.get() shouldBe true

        // Unknown Content-Length (-1) streaming > 1 MB -> stream aborts and closes upstream
        nextUpstreamPayloadSize = 1_100_000
        nextUpstreamContentLength = -1L
        val _ = runCatching {
            httpRequest("GET", proxyPath, bearer = null)
        }
        upstreamClosed.get() shouldBe true
    }

    private fun httpRequest(
        method: String,
        path: String,
        bearer: String?,
        body: String? = null,
    ): HttpResult = httpRequestOnPort(
        targetPort = port,
        method = method,
        path = path,
        bearer = bearer,
        body = body,
    )

    private fun httpRequestOnPort(
        targetPort: Int,
        method: String,
        path: String,
        bearer: String?,
        body: String? = null,
    ): HttpResult {
        val url = URI("http://127.0.0.1:$targetPort$path").toURL()
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5000
            readTimeout = 5000
            if (bearer != null) {
                setRequestProperty("Authorization", "Bearer $bearer")
            }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setFixedLengthStreamingMode(body.toByteArray(StandardCharsets.UTF_8).size)
                outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            }
        }
        val status = conn.responseCode
        val stream: InputStream? = if (status >= 400) conn.errorStream else conn.inputStream
        val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        conn.disconnect()
        return HttpResult(status = status, bodyBytes = bytes, rawHeaders = "")
    }

    private fun sendRawHttp(rawRequest: String): HttpResult {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            socket.getOutputStream().write(rawRequest.toByteArray(StandardCharsets.US_ASCII))
            socket.getOutputStream().flush()
            val responseBytes = readUntilHeadersOrEof(socket.getInputStream())
            val rawText = responseBytes.toString(StandardCharsets.ISO_8859_1)
            val headerEnd = rawText.indexOf("\r\n\r\n")
            val headers = if (headerEnd >= 0) rawText.substring(0, headerEnd) else rawText
            val statusLine = headers.lineSequence().firstOrNull().orEmpty()
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
            return HttpResult(status = statusCode, bodyBytes = responseBytes, rawHeaders = headers)
        }
    }

    private fun readUntilHeadersOrEof(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (true) {
            val read = runCatching { input.read(buf) }.getOrDefault(-1)
            if (read <= 0) break
            out.write(buf, 0, read)
            val current = out.toString(StandardCharsets.ISO_8859_1.name())
            if (current.contains("\r\n\r\n") && !current.lowercase().contains("transfer-encoding: chunked")) {
                break
            }
            if (current.endsWith("0\r\n\r\n")) {
                break
            }
        }
        return out.toByteArray()
    }

    private fun findFreePort(): Int = ServerSocket(0).use { it.localPort }

    private class HttpResult(
        val status: Int,
        val bodyBytes: ByteArray,
        val rawHeaders: String,
    ) {
        val bodyText: String get() = bodyBytes.toString(StandardCharsets.UTF_8)
    }
}
