package eu.kanade.tachiyomi.companion.api

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.companion.CompanionPreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.network.CompanionSsrfGuard
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import logcat.LogPriority
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.source.service.SourceManager
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Inject
@SingleIn(AppScope::class)
class CompanionApiServer(
    private val extensionManager: ExtensionManager,
    private val sourceManager: SourceManager,
    private val sourcePreferences: SourcePreferences,
    private val companionPreferences: CompanionPreferences,
    private val json: Json,
) {
    private val lock = Any()
    private val grantLock = Any()
    private val secureRandom = SecureRandom()
    private var server: EmbeddedHttpd? = null

    private var imageSigningKey: ByteArray = generateSigningKey()

    private val issuedImageGrants = object : LinkedHashMap<String, IssuedImageGrant>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IssuedImageGrant>?): Boolean {
            return size > MAX_IMAGE_GRANTS
        }
    }

    private val knownChapterToManga =
        object : LinkedHashMap<Pair<Long, String>, KnownChapterEntry>(512, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<Pair<Long, String>, KnownChapterEntry>?,
            ): Boolean {
                return size > MAX_KNOWN_CHAPTERS
            }
        }

    private val _runningState = MutableStateFlow(false)
    val runningState: StateFlow<Boolean> = _runningState.asStateFlow()

    fun isRunning(): Boolean = synchronized(lock) { server?.isAlive == true }

    fun currentBindHost(): String {
        return if (companionPreferences.bindAllInterfaces.get()) "0.0.0.0" else "127.0.0.1"
    }

    fun displayAddress(): String {
        val port = companionPreferences.portNumber()
        val host = if (companionPreferences.bindAllInterfaces.get()) {
            getLocalIpv4Address() ?: "0.0.0.0"
        } else {
            "127.0.0.1"
        }
        return "$host:$port"
    }

    fun startServer() {
        synchronized(lock) {
            if (server?.isAlive == true) return
            val _ = companionPreferences.getOrCreateToken()
            rotateImageSigningKey()
            val bindHost = currentBindHost()
            val port = companionPreferences.portNumber()
            val httpd = EmbeddedHttpd(bindHost, port)
            httpd.start(SOCKET_TIMEOUT_MS, false)
            server = httpd
            _runningState.value = true
            logcat(LogPriority.INFO) { "PanelFlow Companion API started on $bindHost:$port" }
        }
    }

    fun stopServer() {
        synchronized(lock) {
            server?.stop()
            server = null
            rotateImageSigningKey()
            clearAssociationCaches()
            _runningState.value = false
            logcat(LogPriority.INFO) { "PanelFlow Companion API stopped" }
        }
    }

    fun rotateImageSigningKey() {
        synchronized(grantLock) {
            imageSigningKey = generateSigningKey()
            issuedImageGrants.clear()
        }
    }

    private fun clearAssociationCaches() {
        synchronized(grantLock) {
            issuedImageGrants.clear()
            knownChapterToManga.clear()
        }
    }

    private fun generateSigningKey(): ByteArray {
        return ByteArray(32).also { secureRandom.nextBytes(it) }
    }

    fun restartServer() {
        synchronized(lock) {
            stopServer()
            startServer()
        }
    }

    private inner class EmbeddedHttpd(
        hostname: String,
        port: Int,
    ) : NanoHTTPD(hostname, port) {

        override fun serve(session: IHTTPSession): Response {
            val origin = session.headers["origin"]?.trim()?.trimEnd('/')
            if (session.method == Method.OPTIONS) {
                val preflight = newFixedLengthResponse(Response.Status.NO_CONTENT, MIME_PLAINTEXT, "")
                applyCorsHeaders(preflight, origin)
                return preflight
            }

            val hasRequestBody =
                session.headers.containsKey("content-length") ||
                    session.headers.containsKey("transfer-encoding")
            val response = try {
                runBlocking {
                    withTimeout(REQUEST_TIMEOUT_MS) {
                        handleRequest(session)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiHttpException) {
                jsonError(e.status, e.message ?: "Request failed").also {
                    if (e.closeConnection || hasRequestBody) {
                        it.closeConnection(true)
                    }
                }
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "Companion API error on ${session.method} ${session.uri}" }
                jsonError(Response.Status.INTERNAL_ERROR, e.message ?: "Internal server error").also {
                    if (hasRequestBody) {
                        it.closeConnection(true)
                    }
                }
            }

            applyCorsHeaders(response, origin)
            return response
        }

        private suspend fun handleRequest(session: IHTTPSession): Response {
            val path = session.uri.trimEnd('/').ifEmpty { "/" }
            val method = session.method

            // Image proxy requires a strict, short-lived (3-minute) server-minted grant + HMAC
            // bound to the exact source/manga/chapter/page result. General Bearer auth is rejected.
            val imageMatch = IMAGE_ROUTE_REGEX.matchEntire(path)
            if (imageMatch != null) {
                if (method != Method.GET) {
                    throw ApiHttpException(Response.Status.METHOD_NOT_ALLOWED, "Method not allowed")
                }
                val sourceId = parseSourceId(imageMatch.groupValues[1])
                val kind = session.parameters["kind"]?.firstOrNull().orEmpty()
                val grantId = session.parameters["grant"]?.firstOrNull().orEmpty()
                val grant = authorizeSignedImageRequest(session, kind, sourceId, grantId)
                return CompanionSsrfGuard.withRequestGuard {
                    handleImageProxy(grant)
                }
            }

            authorizeBearerRequest(session)

            if (path == "/api/v1/health") {
                requireMethod(method, Method.GET)
                return handleHealth()
            }

            if (path == "/api/v1/extensions") {
                requireMethod(method, Method.GET)
                val onlyEnabled = session.parameters["onlyEnabled"]?.firstOrNull()?.toBooleanStrictOrNull() ?: false
                val includeNotLoaded =
                    session.parameters["includeNotLoaded"]?.firstOrNull()?.toBooleanStrictOrNull() ?: false
                return handleListExtensions(onlyEnabled = onlyEnabled, includeNotLoaded = includeNotLoaded)
            }

            if (path == "/api/v1/search") {
                requireMethod(method, Method.POST)
                val body = readBoundedJsonBody<MultiSearchRequest>(session)
                return CompanionSsrfGuard.withRequestGuard {
                    handleMultiSearch(body)
                }
            }

            val sourceMatch = SOURCE_SUBROUTE_REGEX.matchEntire(path)
                ?: throw ApiHttpException(Response.Status.NOT_FOUND, "Unknown endpoint: $path")
            val sourceId = parseSourceId(sourceMatch.groupValues[1])
            val subRoute = sourceMatch.groupValues[2]

            return when (subRoute) {
                "filters" -> {
                    requireMethod(method, Method.GET)
                    handleGetFilters(sourceId)
                }
                "popular" -> {
                    requireMethod(method, Method.GET)
                    val page = parsePageParam(session)
                    CompanionSsrfGuard.withRequestGuard {
                        handlePopular(sourceId, page)
                    }
                }
                "latest" -> {
                    requireMethod(method, Method.GET)
                    val page = parsePageParam(session)
                    CompanionSsrfGuard.withRequestGuard {
                        handleLatest(sourceId, page)
                    }
                }
                "search" -> when (method) {
                    Method.GET -> {
                        val query = session.parameters["q"]?.firstOrNull().orEmpty()
                        val page = parsePageParam(session)
                        CompanionSsrfGuard.withRequestGuard {
                            handleSourceSearch(sourceId, SourceSearchRequest(query = query, page = page))
                        }
                    }
                    Method.POST -> {
                        val body = readBoundedJsonBody<SourceSearchRequest>(session)
                        CompanionSsrfGuard.withRequestGuard {
                            handleSourceSearch(sourceId, body)
                        }
                    }
                    else -> throw ApiHttpException(Response.Status.METHOD_NOT_ALLOWED, "Method not allowed")
                }
                "manga/details" -> {
                    requireMethod(method, Method.POST)
                    val body = readBoundedJsonBody<MangaDetailsRequest>(session)
                    CompanionSsrfGuard.withRequestGuard {
                        handleMangaDetails(sourceId, body)
                    }
                }
                "manga/chapters" -> {
                    requireMethod(method, Method.POST)
                    val body = readBoundedJsonBody<MangaDetailsRequest>(session)
                    CompanionSsrfGuard.withRequestGuard {
                        handleChapters(sourceId, body)
                    }
                }
                "chapters/pages" -> {
                    requireMethod(method, Method.POST)
                    val body = readBoundedJsonBody<PagesRequest>(session)
                    CompanionSsrfGuard.withRequestGuard {
                        handlePages(sourceId, body)
                    }
                }
                else -> throw ApiHttpException(Response.Status.NOT_FOUND, "Unknown endpoint: $path")
            }
        }
    }

    private suspend fun handleHealth(): NanoHTTPD.Response {
        val loaded = extensionManager.getLoadedExtensions()
        val disabled = sourcePreferences.disabledSources.get()
        val enabledSourcesCount = loaded.sumOf { ext ->
            ext.sources.count { it.id.toString() !in disabled }
        }
        val payload = HealthResponse(
            status = "ok",
            applicationId = BuildConfig.APPLICATION_ID,
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            loadedExtensions = loaded.size,
            enabledSources = enabledSourcesCount,
        )
        return jsonResponse(NanoHTTPD.Response.Status.OK, payload)
    }

    private suspend fun handleListExtensions(onlyEnabled: Boolean, includeNotLoaded: Boolean): NanoHTTPD.Response {
        val disabled = sourcePreferences.disabledSources.get()
        val loaded = extensionManager.getLoadedExtensions().mapNotNull { ext ->
            val sources = ext.sources.mapNotNull { source ->
                val enabled = source.id.toString() !in disabled
                if (onlyEnabled && !enabled) return@mapNotNull null
                SourceDto(
                    id = source.id.toString(),
                    name = source.name,
                    lang = source.lang,
                    supportsLatest = source.supportsLatest,
                    isConfigurable = source is ConfigurableSource,
                    baseUrl = (source as? HttpSource)?.baseUrl,
                    enabled = enabled,
                )
            }
            if (onlyEnabled && sources.isEmpty()) return@mapNotNull null
            ExtensionDto(
                pkgName = ext.pkgName,
                name = ext.name,
                versionName = ext.versionName,
                versionCode = ext.versionCode,
                libVersion = ext.libVersion,
                lang = ext.lang,
                contentWarning = ext.contentWarning.name,
                isShared = ext.isShared,
                sources = sources,
            )
        }
        val notLoaded = if (includeNotLoaded) {
            extensionManager.getNotLoadedExtensions().map { ext ->
                NotLoadedExtensionDto(
                    pkgName = ext.pkgName,
                    name = ext.name,
                    versionName = ext.versionName,
                    versionCode = ext.versionCode,
                    reason = ext.reason::class.simpleName ?: "Unknown",
                )
            }
        } else {
            emptyList()
        }
        return jsonResponse(
            NanoHTTPD.Response.Status.OK,
            ExtensionsResponse(extensions = loaded, notLoaded = notLoaded),
        )
    }

    private suspend fun handleGetFilters(sourceId: Long): NanoHTTPD.Response {
        val source = requireEnabledSource(sourceId)
        val filters = CompanionFilterMapper.toDtoList(source.getFilterList())
        return jsonResponse(
            NanoHTTPD.Response.Status.OK,
            FiltersResponse(sourceId = source.id.toString(), filters = filters),
        )
    }

    private suspend fun handlePopular(sourceId: Long, page: Int): NanoHTTPD.Response {
        val source = requireEnabledSource(sourceId)
        val result = source.getPopularManga(page)
        return jsonResponse(NanoHTTPD.Response.Status.OK, result.toDto(source.id, page))
    }

    private suspend fun handleLatest(sourceId: Long, page: Int): NanoHTTPD.Response {
        val source = requireEnabledSource(sourceId)
        if (!source.supportsLatest) {
            throw ApiHttpException(NanoHTTPD.Response.Status.BAD_REQUEST, "Source does not support latest updates")
        }
        val result = source.getLatestUpdates(page)
        return jsonResponse(NanoHTTPD.Response.Status.OK, result.toDto(source.id, page))
    }

    private suspend fun handleSourceSearch(sourceId: Long, request: SourceSearchRequest): NanoHTTPD.Response {
        val source = requireEnabledSource(sourceId)
        val filterList = CompanionFilterMapper.applyInputs(source.getFilterList(), request.filters)
        val result = source.getSearchManga(request.page.coerceAtLeast(1), request.query, filterList)
        return jsonResponse(NanoHTTPD.Response.Status.OK, result.toDto(source.id, request.page.coerceAtLeast(1)))
    }

    private suspend fun handleMultiSearch(request: MultiSearchRequest): NanoHTTPD.Response {
        val disabled = sourcePreferences.disabledSources.get()
        val loadedSources = extensionManager.getLoadedExtensions()
            .flatMap { it.sources }
            .filterIsInstance<CatalogueSource>()
            .filter { it.id.toString() !in disabled }

        val requestedIds = request.sourceIds.mapNotNull { it.toLongOrNull() }.toSet()
        val targetSources = if (requestedIds.isEmpty()) {
            loadedSources
        } else {
            loadedSources.filter { it.id in requestedIds }
        }

        val page = request.page.coerceAtLeast(1)
        val semaphore = Semaphore(MULTI_SEARCH_CONCURRENCY)
        val results = supervisorScope {
            targetSources.map { source ->
                async {
                    semaphore.withPermit {
                        try {
                            val mangasPage = withTimeout(PER_SOURCE_SEARCH_TIMEOUT_MS) {
                                source.getSearchManga(page, request.query, source.getFilterList())
                            }
                            SourceSearchResultDto(
                                sourceId = source.id.toString(),
                                sourceName = source.name,
                                lang = source.lang,
                                mangas = mangasPage.mangas.map { it.toSummaryDto(source.id) },
                                hasNextPage = mangasPage.hasNextPage,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            SourceSearchResultDto(
                                sourceId = source.id.toString(),
                                sourceName = source.name,
                                lang = source.lang,
                                error = e.message ?: "Search failed",
                            )
                        }
                    }
                }
            }.awaitAll()
        }

        return jsonResponse(
            NanoHTTPD.Response.Status.OK,
            MultiSearchResponse(query = request.query, page = page, results = results),
        )
    }

    private suspend fun handleMangaDetails(sourceId: Long, request: MangaDetailsRequest): NanoHTTPD.Response {
        val source = requireEnabledSource(sourceId)
        val requestedMangaUrl = validateSourceEntityUrl(
            source = source,
            rawUrl = request.url,
            entityLabel = "Manga url",
        )
        val seed = SManga.create().apply {
            url = requestedMangaUrl
            title = request.title
        }
        val update = source.getMangaUpdate(
            manga = seed,
            chapters = emptyList(),
            fetchDetails = true,
            fetchChapters = false,
        )
        val manga = update.manga
        val returnedUrl = manga.url.trim()
        val resolvedMangaUrl = if (returnedUrl.isNotEmpty() && isValidEntityUrlForSource(source, returnedUrl)) {
            returnedUrl
        } else {
            requestedMangaUrl
        }
        val dto = MangaDetailsDto(
            sourceId = source.id.toString(),
            url = resolvedMangaUrl,
            title = manga.title,
            artist = manga.artist,
            author = manga.author,
            description = manga.description,
            genres = manga.getGenres().orEmpty(),
            status = manga.status,
            thumbnailUrl = manga.thumbnail_url,
            thumbnailProxyPath = issueCoverProxyPath(
                sourceId = source.id,
                mangaUrl = resolvedMangaUrl,
                thumbnailUrl = manga.thumbnail_url,
            ),
            initialized = manga.initialized,
            updateStrategy = manga.update_strategy.name,
            memo = manga.memo,
        )
        return jsonResponse(NanoHTTPD.Response.Status.OK, dto)
    }

    private suspend fun handleChapters(sourceId: Long, request: MangaDetailsRequest): NanoHTTPD.Response {
        val source = requireEnabledSource(sourceId)
        val requestedMangaUrl = validateSourceEntityUrl(
            source = source,
            rawUrl = request.url,
            entityLabel = "Manga url",
        )
        val seed = SManga.create().apply {
            url = requestedMangaUrl
            title = request.title
        }
        val update = source.getMangaUpdate(
            manga = seed,
            chapters = emptyList(),
            fetchDetails = false,
            fetchChapters = true,
        )
        val returnedUrl = update.manga.url.trim()
        val resolvedMangaUrl = if (returnedUrl.isNotEmpty() && isValidEntityUrlForSource(source, returnedUrl)) {
            returnedUrl
        } else {
            requestedMangaUrl
        }
        val chapters = update.chapters.map { ch ->
            if (ch.url.isNotBlank() && isValidEntityUrlForSource(source, ch.url.trim())) {
                recordKnownChapter(source.id, ch.url.trim(), resolvedMangaUrl)
            }
            ChapterDto(
                url = ch.url,
                name = ch.name,
                chapterNumber = ch.chapter_number,
                scanlator = ch.scanlator,
                dateUpload = ch.date_upload,
                memo = ch.memo,
            )
        }
        return jsonResponse(
            NanoHTTPD.Response.Status.OK,
            ChaptersResponse(
                sourceId = source.id.toString(),
                mangaUrl = resolvedMangaUrl,
                chapters = chapters,
            ),
        )
    }

    private suspend fun handlePages(sourceId: Long, request: PagesRequest): NanoHTTPD.Response {
        val source = requireEnabledSource(sourceId)
        val requestedChapterUrl = validateSourceEntityUrl(
            source = source,
            rawUrl = request.url,
            entityLabel = "Chapter url",
        )
        val knownManga = lookupKnownChapterManga(source.id, requestedChapterUrl)
            ?.takeIf { isValidEntityUrlForSource(source, it) }
        val providedMangaUrl = request.mangaUrl?.trim().orEmpty()
        if (knownManga != null && providedMangaUrl.isNotEmpty() && knownManga != providedMangaUrl) {
            throw ApiHttpException(
                NanoHTTPD.Response.Status.BAD_REQUEST,
                "Specified mangaUrl does not match the recorded chapter association",
            )
        }
        val associatedMangaUrl = when {
            knownManga != null -> knownManga
            providedMangaUrl.isNotEmpty() -> validateSourceEntityUrl(
                source = source,
                rawUrl = providedMangaUrl,
                entityLabel = "Manga url",
            )
            else -> ""
        }

        val chapter = SChapter.create().apply {
            url = requestedChapterUrl
            name = request.name
            chapter_number = request.chapterNumber
        }
        val pages = source.getPageList(chapter)
        val resolveSemaphore = Semaphore(PAGE_RESOLUTION_CONCURRENCY)
        val resolvedPages = supervisorScope {
            pages.mapIndexed { listIndex, page ->
                async {
                    val resolvedPageIndex = if (page.index >= 0) page.index else listIndex
                    val directOrResolvedImageUrl = page.imageUrl?.trim()?.takeIf { it.isNotEmpty() }
                        ?: resolvePageImageUrlSafely(
                            source = source,
                            page = page,
                            resolveSemaphore = resolveSemaphore,
                        )
                    val safeImageUrl = directOrResolvedImageUrl
                        ?.takeIf { CompanionSsrfGuard.isPublicHttpUriSyntax(it) }
                    PageDto(
                        index = page.index,
                        number = page.number,
                        pageUrl = page.url,
                        imageUrl = safeImageUrl,
                        proxyPath = issuePageProxyPath(
                            sourceId = source.id,
                            mangaUrl = associatedMangaUrl,
                            chapterUrl = requestedChapterUrl,
                            pageIndex = resolvedPageIndex,
                            pageUrl = page.url,
                            imageUrl = safeImageUrl,
                        ),
                    )
                }
            }.awaitAll()
        }
        return jsonResponse(
            NanoHTTPD.Response.Status.OK,
            PagesResponse(
                sourceId = source.id.toString(),
                chapterUrl = requestedChapterUrl,
                pages = resolvedPages,
            ),
        )
    }

    private suspend fun resolvePageImageUrlSafely(
        source: Source,
        page: Page,
        resolveSemaphore: Semaphore,
    ): String? {
        val httpSource = source as? HttpSource ?: return null
        val pageUrl = page.url.trim()
        if (!isValidPageResolutionUrl(httpSource, pageUrl)) {
            return null
        }
        return resolveSemaphore.withPermit {
            try {
                // NetworkHelper.client attaches GuardedDns(activeOnly = true) and
                // GuardedNetworkInterceptor(activeOnly = true), enforced while activeGuardDepth > 0.
                val resolved = withTimeout(PER_PAGE_IMAGE_URL_TIMEOUT_MS) {
                    CompanionSsrfGuard.withRequestGuard {
                        httpSource.getImageUrl(page)
                    }
                }
                resolved.trim().takeIf {
                    it.isNotEmpty() && CompanionSsrfGuard.isPublicHttpUriSyntax(it)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logcat(LogPriority.WARN, e) {
                    "Failed to safely resolve image URL for source ${httpSource.id} page ${page.index}"
                }
                null
            }
        }
    }

    private suspend fun handleImageProxy(grant: IssuedImageGrant): NanoHTTPD.Response {
        val source = requireEnabledSource(grant.sourceId)
        val httpSource = source as? HttpSource
            ?: throw ApiHttpException(
                NanoHTTPD.Response.Status.BAD_REQUEST,
                "Source ${grant.sourceId} does not support HTTP image retrieval",
            )

        if (!CompanionSsrfGuard.isPublicHttpUriSyntax(grant.imageUrl)) {
            throw ApiHttpException(
                NanoHTTPD.Response.Status.BAD_REQUEST,
                "Associated imageUrl must be a public http/https URL",
            )
        }

        // GuardedImagePage implements CompanionSsrfGuard.SsrfGuardedRequest so OkHttpExtensions
        // attaches GuardedDns + GuardedNetworkInterceptor to this call without modifying parsers,
        // headers, or cookies.
        val page = GuardedImagePage(
            index = if (grant.pageIndex >= 0) grant.pageIndex else 0,
            url = grant.pageUrl,
            imageUrl = grant.imageUrl,
        )

        val maxImageBytes = companionPreferences.maxImageSizeBytes()
        val upstream = try {
            httpSource.getImage(page)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            throw ApiHttpException(badGatewayStatus, e.message ?: "Upstream HTTP error ${e.code}")
        } catch (e: IOException) {
            throw ApiHttpException(badGatewayStatus, e.message ?: "Upstream image fetch failed")
        }

        return try {
            val contentLength = upstream.body.contentLength()
            if (contentLength > maxImageBytes) {
                upstream.close()
                throw ApiHttpException(
                    badGatewayStatus,
                    "Upstream image size ($contentLength bytes) exceeds $maxImageBytes byte limit",
                )
            }

            val contentType = upstream.body.contentType()?.toString() ?: "image/jpeg"
            val boundedStream = BoundedResponseInputStream(
                delegate = upstream.body.byteStream(),
                upstreamResponse = upstream,
                maxBytes = maxImageBytes,
                expectedContentLength = contentLength,
            )

            val response = if (contentLength >= 0L) {
                NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK,
                    contentType,
                    boundedStream,
                    contentLength,
                )
            } else {
                NanoHTTPD.newChunkedResponse(NanoHTTPD.Response.Status.OK, contentType, boundedStream)
            }
            boundedStream.attachNanoResponse(response)
            response.addHeader("Cache-Control", "private, max-age=180")
            response
        } catch (t: Throwable) {
            upstream.close()
            throw t
        }
    }

    private suspend fun requireEnabledSource(sourceId: Long): Source {
        val source = sourceManager.get(sourceId)
            ?: throw ApiHttpException(NanoHTTPD.Response.Status.NOT_FOUND, "Source $sourceId not found")
        val disabled = sourcePreferences.disabledSources.get()
        if (source.id.toString() in disabled) {
            throw ApiHttpException(NanoHTTPD.Response.Status.FORBIDDEN, "Source $sourceId is disabled")
        }
        return source
    }

    private fun authorizeBearerRequest(session: NanoHTTPD.IHTTPSession) {
        val expected = companionPreferences.getOrCreateToken()
        val authHeader = session.headers["authorization"]?.trim().orEmpty()
        if (!authHeader.startsWith("Bearer ", ignoreCase = true)) {
            throw ApiHttpException(NanoHTTPD.Response.Status.UNAUTHORIZED, "Missing Bearer authorization token")
        }
        val provided = authHeader.substring(7).trim()
        if (!constantTimeEquals(expected, provided)) {
            throw ApiHttpException(NanoHTTPD.Response.Status.UNAUTHORIZED, "Invalid API token")
        }
    }

    private fun authorizeSignedImageRequest(
        session: NanoHTTPD.IHTTPSession,
        kind: String,
        sourceId: Long,
        grantId: String,
    ): IssuedImageGrant {
        if (kind != KIND_PAGE && kind != KIND_COVER) {
            throw ApiHttpException(NanoHTTPD.Response.Status.UNAUTHORIZED, "Invalid image token scope")
        }
        if (grantId.isBlank()) {
            throw ApiHttpException(NanoHTTPD.Response.Status.UNAUTHORIZED, "Missing image grant identifier")
        }
        val expStr = session.parameters["exp"]?.firstOrNull()
        val sig = session.parameters["sig"]?.firstOrNull()
        val exp = expStr?.toLongOrNull()
            ?: throw ApiHttpException(NanoHTTPD.Response.Status.UNAUTHORIZED, "Missing image authorization")
        val now = System.currentTimeMillis()
        if (sig.isNullOrBlank() || exp < now || exp > now + IMAGE_SIGNATURE_TTL_MS + MAX_CLOCK_SKEW_MS) {
            throw ApiHttpException(NanoHTTPD.Response.Status.UNAUTHORIZED, "Image signature expired or invalid")
        }

        val (grant, expectedSig) = synchronized(grantLock) {
            val entry = lookupImageGrantLocked(grantId, now)
                ?: throw ApiHttpException(
                    NanoHTTPD.Response.Status.UNAUTHORIZED,
                    "Image grant missing, expired, or not issued by source",
                )
            entry to computeImageHmac(
                key = imageSigningKey,
                grant = entry,
            )
        }

        if (grant.sourceId != sourceId || grant.kind != kind || grant.expiresAt != exp) {
            throw ApiHttpException(NanoHTTPD.Response.Status.UNAUTHORIZED, "Image grant association mismatch")
        }

        when (grant.kind) {
            KIND_COVER -> {
                if (grant.mangaUrl.isBlank() || grant.chapterUrl.isNotEmpty() || grant.pageUrl.isNotEmpty()) {
                    throw ApiHttpException(NanoHTTPD.Response.Status.UNAUTHORIZED, "Invalid cover grant association")
                }
            }
            KIND_PAGE -> {
                if (grant.chapterUrl.isBlank() || grant.pageIndex < 0 || grant.imageUrl.isBlank()) {
                    throw ApiHttpException(NanoHTTPD.Response.Status.UNAUTHORIZED, "Invalid page grant association")
                }
            }
            else -> throw ApiHttpException(NanoHTTPD.Response.Status.UNAUTHORIZED, "Unsupported image grant kind")
        }

        if (!constantTimeEquals(expectedSig, sig)) {
            throw ApiHttpException(NanoHTTPD.Response.Status.UNAUTHORIZED, "Invalid image signature")
        }
        return grant
    }

    private fun issueCoverProxyPath(
        sourceId: Long,
        mangaUrl: String,
        thumbnailUrl: String?,
    ): String? {
        if (mangaUrl.isBlank() || thumbnailUrl.isNullOrBlank()) return null
        if (!CompanionSsrfGuard.isPublicHttpUriSyntax(thumbnailUrl)) return null
        return storeAndSignGrant(
            kind = KIND_COVER,
            sourceId = sourceId,
            mangaUrl = mangaUrl,
            chapterUrl = "",
            pageIndex = -1,
            pageUrl = "",
            imageUrl = thumbnailUrl,
        )
    }

    private fun issuePageProxyPath(
        sourceId: Long,
        mangaUrl: String,
        chapterUrl: String,
        pageIndex: Int,
        pageUrl: String,
        imageUrl: String?,
    ): String? {
        if (chapterUrl.isBlank() || pageIndex < 0 || imageUrl.isNullOrBlank()) return null
        if (pageUrl.isBlank() && imageUrl.isBlank()) return null
        if (!CompanionSsrfGuard.isPublicHttpUriSyntax(imageUrl)) return null
        return storeAndSignGrant(
            kind = KIND_PAGE,
            sourceId = sourceId,
            mangaUrl = mangaUrl,
            chapterUrl = chapterUrl,
            pageIndex = pageIndex,
            pageUrl = pageUrl,
            imageUrl = imageUrl,
        )
    }

    private fun storeAndSignGrant(
        kind: String,
        sourceId: Long,
        mangaUrl: String,
        chapterUrl: String,
        pageIndex: Int,
        pageUrl: String,
        imageUrl: String,
    ): String {
        val now = System.currentTimeMillis()
        val exp = now + IMAGE_SIGNATURE_TTL_MS
        val grantBytes = ByteArray(16).also { secureRandom.nextBytes(it) }
        val grantId = Base64.getUrlEncoder().withoutPadding().encodeToString(grantBytes)
        val grant = IssuedImageGrant(
            grantId = grantId,
            kind = kind,
            sourceId = sourceId,
            mangaUrl = mangaUrl,
            chapterUrl = chapterUrl,
            pageIndex = pageIndex,
            pageUrl = pageUrl,
            imageUrl = imageUrl,
            expiresAt = exp,
        )
        val sig = synchronized(grantLock) {
            pruneExpiredGrantsLocked(now)
            issuedImageGrants[grantId] = grant
            computeImageHmac(imageSigningKey, grant)
        }
        val encodedKind = URLEncoder.encode(kind, StandardCharsets.UTF_8.name())
        val encodedGrant = URLEncoder.encode(grantId, StandardCharsets.UTF_8.name())
        return "/api/v1/sources/$sourceId/image?kind=$encodedKind&grant=$encodedGrant&exp=$exp&sig=$sig"
    }

    private fun lookupImageGrantLocked(grantId: String, now: Long): IssuedImageGrant? {
        pruneExpiredGrantsLocked(now)
        val entry = issuedImageGrants[grantId] ?: return null
        if (entry.expiresAt < now) {
            val _ = issuedImageGrants.remove(grantId)
            return null
        }
        return entry
    }

    private fun pruneExpiredGrantsLocked(now: Long) {
        val iterator = issuedImageGrants.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.expiresAt < now) {
                iterator.remove()
            }
        }
    }

    private fun recordKnownChapter(sourceId: Long, chapterUrl: String, mangaUrl: String) {
        if (chapterUrl.isBlank() || mangaUrl.isBlank()) return
        val now = System.currentTimeMillis()
        synchronized(grantLock) {
            pruneKnownMapsLocked(now)
            knownChapterToManga[sourceId to chapterUrl] = KnownChapterEntry(
                mangaUrl = mangaUrl,
                expiresAt = now + KNOWN_ENTITY_TTL_MS,
            )
        }
    }

    private fun lookupKnownChapterManga(sourceId: Long, chapterUrl: String): String? {
        val trimmed = chapterUrl.trim()
        if (trimmed.isEmpty()) return null
        val now = System.currentTimeMillis()
        synchronized(grantLock) {
            pruneKnownMapsLocked(now)
            val entry = knownChapterToManga[sourceId to trimmed] ?: return null
            if (entry.expiresAt < now) {
                val _ = knownChapterToManga.remove(sourceId to trimmed)
                return null
            }
            return entry.mangaUrl
        }
    }

    private fun pruneKnownMapsLocked(now: Long) {
        val chapterIt = knownChapterToManga.entries.iterator()
        while (chapterIt.hasNext()) {
            if (chapterIt.next().value.expiresAt < now) chapterIt.remove()
        }
    }

    private fun validateSourceEntityUrl(
        source: Source,
        rawUrl: String,
        entityLabel: String,
    ): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            throw ApiHttpException(NanoHTTPD.Response.Status.BAD_REQUEST, "$entityLabel is required")
        }
        if (!isValidEntityUrlForSource(source, trimmed)) {
            throw ApiHttpException(
                NanoHTTPD.Response.Status.BAD_REQUEST,
                "$entityLabel is not a valid path or origin URL for source ${source.id}",
            )
        }
        return trimmed
    }

    private fun isValidEntityUrlForSource(
        source: Source,
        trimmed: String,
    ): Boolean {
        if (trimmed.length > MAX_ENTITY_URL_LENGTH) return false
        if (trimmed.any { it.code < 0x20 || it.code == 0x7F || it.isWhitespace() }) return false
        if (trimmed.contains('\\') || trimmed.startsWith("//")) return false

        if (!trimmed.contains("://")) {
            val firstDelim = trimmed.indexOfAny(charArrayOf('/', '?', '#'))
            val colonIdx = trimmed.indexOf(':')
            if (colonIdx >= 0 && (firstDelim == -1 || colonIdx < firstDelim)) {
                return false
            }
            val pathOnly = trimmed.substringBefore('?').substringBefore('#')
            if (pathOnly.split('/').any { it == ".." }) return false

            val httpSource = source as? HttpSource ?: return true
            val baseUrl = httpSource.baseUrl.toHttpUrlOrNull() ?: return false
            if (!CompanionSsrfGuard.isPublicHttpUrlSyntax(baseUrl)) return false

            val joined = (httpSource.baseUrl + trimmed).toHttpUrlOrNull() ?: return false
            if (!CompanionSsrfGuard.isPublicHttpUrlSyntax(joined)) return false
            if (joined.username.isNotEmpty() || joined.password.isNotEmpty()) return false
            return joined.host.equals(baseUrl.host, ignoreCase = true) && joined.port == baseUrl.port
        }

        val parsed = trimmed.toHttpUrlOrNull() ?: return false
        if (!CompanionSsrfGuard.isPublicHttpUrlSyntax(parsed)) return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false

        val baseUrl = (source as? HttpSource)?.baseUrl?.toHttpUrlOrNull() ?: return false
        if (!CompanionSsrfGuard.isPublicHttpUrlSyntax(baseUrl)) return false
        return hostsShareSite(parsed, baseUrl)
    }

    private fun isValidPageResolutionUrl(
        source: HttpSource,
        trimmed: String,
    ): Boolean {
        if (trimmed.isEmpty() || trimmed.length > MAX_ENTITY_URL_LENGTH) return false
        if (trimmed.any { it.code < 0x20 || it.code == 0x7F || it.isWhitespace() }) return false
        if (trimmed.contains('\\') || trimmed.startsWith("//")) return false

        if (!trimmed.contains("://")) {
            val firstDelim = trimmed.indexOfAny(charArrayOf('/', '?', '#'))
            val colonIdx = trimmed.indexOf(':')
            if (colonIdx >= 0 && (firstDelim == -1 || colonIdx < firstDelim)) {
                return false
            }
            val pathOnly = trimmed.substringBefore('?').substringBefore('#')
            if (pathOnly.split('/').any { it == ".." }) return false

            val baseUrl = source.baseUrl.toHttpUrlOrNull() ?: return false
            if (!CompanionSsrfGuard.isPublicHttpUrlSyntax(baseUrl)) return false
            val joined = (source.baseUrl + trimmed).toHttpUrlOrNull() ?: return false
            return CompanionSsrfGuard.isPublicHttpUrlSyntax(joined)
        }

        val parsed = trimmed.toHttpUrlOrNull() ?: return false
        return CompanionSsrfGuard.isPublicHttpUrlSyntax(parsed)
    }

    private fun hostsShareSite(urlA: HttpUrl, urlB: HttpUrl): Boolean {
        if (urlA.host.equals(urlB.host, ignoreCase = true)) return true
        val topA = runCatching { urlA.topPrivateDomain()?.lowercase() }.getOrNull() ?: return false
        val topB = runCatching { urlB.topPrivateDomain()?.lowercase() }.getOrNull() ?: return false
        return topA == topB
    }

    private fun computeImageHmac(
        key: ByteArray,
        grant: IssuedImageGrant,
    ): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val payload = buildString {
            append(grant.grantId).append('|')
            append(grant.kind).append('|')
            append(grant.sourceId).append('|')
            append(grant.mangaUrl).append('|')
            append(grant.chapterUrl).append('|')
            append(grant.pageIndex).append('|')
            append(grant.pageUrl).append('|')
            append(grant.imageUrl).append('|')
            append(grant.expiresAt)
        }
        return mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun applyCorsHeaders(response: NanoHTTPD.Response, origin: String?) {
        if (origin.isNullOrBlank()) return
        val allowed = companionPreferences.parsedAllowedOrigins()
        if (origin in allowed) {
            response.addHeader("Access-Control-Allow-Origin", origin)
            response.addHeader("Vary", "Origin")
            response.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            response.addHeader("Access-Control-Allow-Headers", "Authorization, Content-Type")
            response.addHeader("Access-Control-Allow-Private-Network", "true")
            response.addHeader("Access-Control-Max-Age", "3600")
        }
    }

    private inline fun <reified T> readBoundedJsonBody(session: NanoHTTPD.IHTTPSession): T {
        return decodeBoundedJsonBody(session, serializer())
    }

    private fun <T> decodeBoundedJsonBody(
        session: NanoHTTPD.IHTTPSession,
        deserializer: KSerializer<T>,
    ): T {
        val rawBody = readBoundedBodyString(session)
        return try {
            json.decodeFromString(deserializer, rawBody)
        } catch (e: Exception) {
            throw ApiHttpException(NanoHTTPD.Response.Status.BAD_REQUEST, "Invalid JSON payload: ${e.message}")
        }
    }

    private fun readBoundedBodyString(session: NanoHTTPD.IHTTPSession): String {
        val contentLengthHeader = session.headers["content-length"]
        val transferEncodingHeader = session.headers["transfer-encoding"]
        val stream = session.inputStream

        if (contentLengthHeader != null && transferEncodingHeader != null) {
            throw ApiHttpException(
                NanoHTTPD.Response.Status.BAD_REQUEST,
                "Request cannot contain both Transfer-Encoding and Content-Length",
                closeConnection = true,
            )
        }

        val bytes = when {
            transferEncodingHeader != null -> {
                val trimmedTe = transferEncodingHeader.trim()
                if (!trimmedTe.equals("chunked", ignoreCase = true)) {
                    throw ApiHttpException(
                        NanoHTTPD.Response.Status.BAD_REQUEST,
                        "Unsupported Transfer-Encoding: only chunked is supported",
                        closeConnection = true,
                    )
                }
                readBoundedChunkedBody(stream)
            }
            contentLengthHeader != null -> {
                val trimmedCl = contentLengthHeader.trim()
                if (trimmedCl.isEmpty() || !trimmedCl.all { it in '0'..'9' }) {
                    throw ApiHttpException(
                        NanoHTTPD.Response.Status.BAD_REQUEST,
                        "Malformed, negative, or ambiguous Content-Length header",
                        closeConnection = true,
                    )
                }
                val contentLength = trimmedCl.toLongOrNull()
                    ?: throw ApiHttpException(
                        payloadTooLargeStatus,
                        "Request body exceeds 1 MB limit",
                        closeConnection = true,
                    )
                if (contentLength > MAX_BODY_BYTES) {
                    throw ApiHttpException(
                        payloadTooLargeStatus,
                        "Request body exceeds 1 MB limit",
                        closeConnection = true,
                    )
                }
                readExactBounded(stream, contentLength)
            }
            else -> {
                throw ApiHttpException(
                    lengthRequiredStatus,
                    "Content-Length or Transfer-Encoding: chunked header is required",
                    closeConnection = true,
                )
            }
        }

        val rawBody = bytes.toString(StandardCharsets.UTF_8)
        if (rawBody.isBlank()) {
            throw ApiHttpException(NanoHTTPD.Response.Status.BAD_REQUEST, "JSON request body is required")
        }
        return rawBody
    }

    private fun readExactBounded(stream: InputStream, expectedLength: Long): ByteArray {
        val initialCapacity = expectedLength.coerceIn(0L, 8192L).toInt()
        val out = ByteArrayOutputStream(initialCapacity)
        val buffer = ByteArray(8192)
        var remaining = expectedLength
        var totalRead = 0L
        while (remaining > 0L) {
            val toRead = minOf(remaining, buffer.size.toLong()).toInt()
            val read = stream.read(buffer, 0, toRead)
            if (read == -1) {
                throw ApiHttpException(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "Unexpected EOF while reading body",
                    closeConnection = true,
                )
            }
            if (read.toLong() > MAX_BODY_BYTES - totalRead) {
                throw ApiHttpException(
                    payloadTooLargeStatus,
                    "Request body exceeds 1 MB limit",
                    closeConnection = true,
                )
            }
            totalRead += read.toLong()
            out.write(buffer, 0, read)
            remaining -= read.toLong()
        }
        return out.toByteArray()
    }

    private fun readBoundedChunkedBody(stream: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var totalPayload = 0L
        while (true) {
            val sizeLine = readCrLfLineStrict(stream, MAX_CHUNK_LINE_BYTES)
                ?: throw ApiHttpException(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "Unexpected EOF in chunked body",
                    closeConnection = true,
                )
            val semiIdx = sizeLine.indexOf(';')
            val hexPart = if (semiIdx >= 0) {
                val extension = sizeLine.substring(semiIdx + 1)
                if (extension.any { (it.code < 0x20 && it != '\t') || it.code == 0x7F }) {
                    throw ApiHttpException(
                        NanoHTTPD.Response.Status.BAD_REQUEST,
                        "Invalid chunk extension",
                        closeConnection = true,
                    )
                }
                sizeLine.substring(0, semiIdx).trimEnd(' ', '\t')
            } else {
                sizeLine.trimEnd(' ', '\t')
            }

            if (
                hexPart.isEmpty() ||
                hexPart.length > 8 ||
                !hexPart.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            ) {
                throw ApiHttpException(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "Invalid chunk size",
                    closeConnection = true,
                )
            }

            val chunkSize = hexPart.toLong(16)
            if (chunkSize == 0L) {
                readAndValidateTrailers(stream)
                break
            }
            if (chunkSize > MAX_BODY_BYTES - totalPayload) {
                throw ApiHttpException(
                    payloadTooLargeStatus,
                    "Chunked request body exceeds 1 MB limit",
                    closeConnection = true,
                )
            }

            var remaining = chunkSize
            while (remaining > 0L) {
                val toRead = minOf(remaining, buffer.size.toLong()).toInt()
                val read = stream.read(buffer, 0, toRead)
                if (read == -1) {
                    throw ApiHttpException(
                        NanoHTTPD.Response.Status.BAD_REQUEST,
                        "Unexpected EOF in chunked body",
                        closeConnection = true,
                    )
                }
                if (read.toLong() > MAX_BODY_BYTES - totalPayload) {
                    throw ApiHttpException(
                        payloadTooLargeStatus,
                        "Chunked request body exceeds 1 MB limit",
                        closeConnection = true,
                    )
                }
                totalPayload += read.toLong()
                out.write(buffer, 0, read)
                remaining -= read.toLong()
            }

            val cr = stream.read()
            val lf = stream.read()
            if (cr != '\r'.code || lf != '\n'.code) {
                throw ApiHttpException(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "Missing CRLF after chunk data",
                    closeConnection = true,
                )
            }
        }
        return out.toByteArray()
    }

    private fun readAndValidateTrailers(stream: InputStream) {
        var trailerCount = 0
        var trailerBytes = 0
        while (true) {
            val trailer = readCrLfLineStrict(stream, MAX_CHUNK_LINE_BYTES)
                ?: throw ApiHttpException(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "Unexpected EOF while reading chunked trailers",
                    closeConnection = true,
                )
            if (trailer.isEmpty()) break

            trailerCount++
            if (trailerCount > MAX_TRAILER_HEADERS) {
                throw ApiHttpException(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "Chunked trailer header count exceeds limit",
                    closeConnection = true,
                )
            }
            trailerBytes += trailer.length + 2
            if (trailerBytes > MAX_TRAILER_BYTES) {
                throw ApiHttpException(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "Chunked trailer headers exceed size limit",
                    closeConnection = true,
                )
            }
            if (!isValidTrailerHeaderLine(trailer)) {
                throw ApiHttpException(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "Malformed chunked trailer header",
                    closeConnection = true,
                )
            }
        }
    }

    private fun isValidTrailerHeaderLine(line: String): Boolean {
        val colonIdx = line.indexOf(':')
        if (colonIdx <= 0) return false
        val name = line.substring(0, colonIdx)
        val value = line.substring(colonIdx + 1)
        if (!name.all { isHttpTokenChar(it) }) return false
        return value.none { (it.code < 0x20 && it != '\t') || it.code == 0x7F }
    }

    private fun isHttpTokenChar(ch: Char): Boolean {
        return ch in '0'..'9' ||
            ch in 'a'..'z' ||
            ch in 'A'..'Z' ||
            ch in "!#$%&'*+-.^_`|~"
    }

    private fun readCrLfLineStrict(stream: InputStream, maxLen: Int): String? {
        val sb = StringBuilder()
        while (true) {
            val b = stream.read()
            if (b == -1) {
                if (sb.isEmpty()) return null
                throw ApiHttpException(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "Unexpected EOF before CRLF",
                    closeConnection = true,
                )
            }
            if (b == 0) {
                throw ApiHttpException(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "Invalid NUL byte in chunk framing",
                    closeConnection = true,
                )
            }
            if (b == '\r'.code) {
                val next = stream.read()
                if (next != '\n'.code) {
                    throw ApiHttpException(
                        NanoHTTPD.Response.Status.BAD_REQUEST,
                        "CR must be followed by LF",
                        closeConnection = true,
                    )
                }
                return sb.toString()
            }
            if (b == '\n'.code) {
                throw ApiHttpException(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "Bare LF is not valid chunk framing",
                    closeConnection = true,
                )
            }
            if (sb.length >= maxLen) {
                throw ApiHttpException(
                    NanoHTTPD.Response.Status.BAD_REQUEST,
                    "Chunk header line too long",
                    closeConnection = true,
                )
            }
            sb.append(b.toChar())
        }
    }

    private inline fun <reified T> jsonResponse(status: NanoHTTPD.Response.IStatus, body: T): NanoHTTPD.Response {
        val encoded = json.encodeToString(body)
        return NanoHTTPD.newFixedLengthResponse(status, "application/json; charset=utf-8", encoded)
    }

    private fun jsonError(status: NanoHTTPD.Response.IStatus, message: String): NanoHTTPD.Response {
        return jsonResponse(status, ApiErrorResponse(error = message, code = status.requestStatus))
    }

    private fun eu.kanade.tachiyomi.source.model.MangasPage.toDto(sourceId: Long, page: Int): MangasPageDto {
        return MangasPageDto(
            sourceId = sourceId.toString(),
            page = page,
            hasNextPage = hasNextPage,
            mangas = mangas.map { it.toSummaryDto(sourceId) },
        )
    }

    private fun SManga.toSummaryDto(sourceId: Long): MangaSummaryDto {
        return MangaSummaryDto(
            url = url,
            title = title,
            thumbnailUrl = thumbnail_url,
            thumbnailProxyPath = issueCoverProxyPath(
                sourceId = sourceId,
                mangaUrl = url,
                thumbnailUrl = thumbnail_url,
            ),
        )
    }

    private fun parseSourceId(raw: String): Long {
        return raw.toLongOrNull()
            ?: throw ApiHttpException(NanoHTTPD.Response.Status.BAD_REQUEST, "Invalid sourceId: $raw")
    }

    private fun parsePageParam(session: NanoHTTPD.IHTTPSession): Int {
        return (session.parameters["page"]?.firstOrNull()?.toIntOrNull() ?: 1).coerceAtLeast(1)
    }

    private fun requireMethod(actual: NanoHTTPD.Method, expected: NanoHTTPD.Method) {
        if (actual != expected) {
            throw ApiHttpException(NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED, "Expected $expected")
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun getLocalIpv4Address(): String? {
        return runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList()
                ?.asSequence()
                ?.filter { it.isUp && !it.isLoopback }
                ?.flatMap { it.inetAddresses.toList().asSequence() }
                ?.filterIsInstance<Inet4Address>()
                ?.firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                ?.hostAddress
        }.getOrNull()
    }

    private fun httpStatus(code: Int, description: String): NanoHTTPD.Response.IStatus =
        object : NanoHTTPD.Response.IStatus {
            override fun getDescription(): String = "$code $description"
            override fun getRequestStatus(): Int = code
        }

    private data class IssuedImageGrant(
        val grantId: String,
        val kind: String,
        val sourceId: Long,
        val mangaUrl: String,
        val chapterUrl: String,
        val pageIndex: Int,
        val pageUrl: String,
        val imageUrl: String,
        val expiresAt: Long,
    )

    private data class KnownChapterEntry(
        val mangaUrl: String,
        val expiresAt: Long,
    )

    private class GuardedImagePage(
        index: Int,
        url: String,
        imageUrl: String,
    ) : Page(index = index, url = url, imageUrl = imageUrl), CompanionSsrfGuard.SsrfGuardedRequest

    private class ApiHttpException(
        val status: NanoHTTPD.Response.IStatus,
        message: String,
        val closeConnection: Boolean = false,
    ) : RuntimeException(message)

    private class BoundedResponseInputStream(
        delegate: InputStream,
        private val upstreamResponse: okhttp3.Response,
        private val maxBytes: Long,
        private val expectedContentLength: Long,
    ) : FilterInputStream(delegate) {
        private val closed = AtomicBoolean(false)

        @Volatile
        private var nanoResponse: NanoHTTPD.Response? = null
        private var totalRead = 0L

        fun attachNanoResponse(response: NanoHTTPD.Response) {
            nanoResponse = response
        }

        override fun read(): Int {
            val value = try {
                super.read()
            } catch (t: Throwable) {
                abortAndClose()
                throw t
            }
            if (value == -1) {
                if (expectedContentLength > 0L && totalRead < expectedContentLength) {
                    nanoResponse?.closeConnection(true)
                }
                close()
                return -1
            }
            recordBytes(1L)
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len <= 0) {
                return try {
                    super.read(b, off, len)
                } catch (t: Throwable) {
                    abortAndClose()
                    throw t
                }
            }
            val remainingAllowance = (maxBytes - totalRead).coerceAtLeast(0L)
            val cappedLen = minOf(len.toLong(), remainingAllowance + 1L).toInt()
            val read = try {
                super.read(b, off, cappedLen)
            } catch (t: Throwable) {
                abortAndClose()
                throw t
            }
            if (read == -1) {
                if (expectedContentLength > 0L && totalRead < expectedContentLength) {
                    nanoResponse?.closeConnection(true)
                }
                close()
                return -1
            }
            if (read > 0) {
                recordBytes(read.toLong())
            }
            return read
        }

        override fun skip(n: Long): Long {
            if (n <= 0L) return 0L
            val remainingAllowance = (maxBytes - totalRead).coerceAtLeast(0L)
            val cappedSkip = minOf(n, remainingAllowance + 1L)
            val skipped = try {
                super.skip(cappedSkip)
            } catch (t: Throwable) {
                abortAndClose()
                throw t
            }
            if (skipped > 0L) {
                recordBytes(skipped)
            }
            return skipped
        }

        private fun recordBytes(delta: Long) {
            if (delta > maxBytes - totalRead) {
                abortAndClose()
                throw IOException("Upstream image exceeded maximum allowed size of $maxBytes bytes")
            }
            totalRead += delta
        }

        private fun abortAndClose() {
            nanoResponse?.closeConnection(true)
            close()
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            var firstError: Throwable? = null
            try {
                super.close()
            } catch (t: Throwable) {
                firstError = t
            } finally {
                try {
                    upstreamResponse.close()
                } catch (t: Throwable) {
                    if (firstError == null) {
                        firstError = t
                    } else {
                        firstError.addSuppressed(t)
                    }
                }
            }
            if (firstError != null) {
                throw firstError
            }
        }
    }

    private val lengthRequiredStatus = httpStatus(411, "Length Required")
    private val payloadTooLargeStatus = httpStatus(413, "Payload Too Large")
    private val badGatewayStatus = httpStatus(502, "Bad Gateway")

    companion object {
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val REQUEST_TIMEOUT_MS = 60_000L
        private const val PER_SOURCE_SEARCH_TIMEOUT_MS = 20_000L
        private const val IMAGE_SIGNATURE_TTL_MS = 3L * 60L * 1000L
        private const val KNOWN_ENTITY_TTL_MS = 30L * 60L * 1000L
        private const val MAX_CLOCK_SKEW_MS = 5_000L
        private const val MAX_BODY_BYTES = 1_048_576L
        private const val MAX_CHUNK_LINE_BYTES = 1024
        private const val MAX_TRAILER_HEADERS = 16
        private const val MAX_TRAILER_BYTES = 4096
        private const val MAX_IMAGE_GRANTS = 4096
        private const val MAX_KNOWN_CHAPTERS = 4096
        private const val MAX_ENTITY_URL_LENGTH = 2048
        private const val MULTI_SEARCH_CONCURRENCY = 4
        private const val PAGE_RESOLUTION_CONCURRENCY = 4
        private const val PER_PAGE_IMAGE_URL_TIMEOUT_MS = 10_000L
        private const val KIND_PAGE = "page"
        private const val KIND_COVER = "cover"

        private val IMAGE_ROUTE_REGEX = Regex("^/api/v1/sources/(-?\\d+)/image$")
        private val SOURCE_SUBROUTE_REGEX = Regex("^/api/v1/sources/(-?\\d+)/(.+)$")
    }
}
