package eu.kanade.tachiyomi.companion.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class ApiErrorResponse(
    val error: String,
    val code: Int,
)

@Serializable
data class HealthResponse(
    val status: String,
    val applicationId: String,
    val versionName: String,
    val versionCode: Int,
    val loadedExtensions: Int,
    val enabledSources: Int,
)

@Serializable
data class ExtensionsResponse(
    val extensions: List<ExtensionDto>,
    val notLoaded: List<NotLoadedExtensionDto> = emptyList(),
)

@Serializable
data class ExtensionDto(
    val pkgName: String,
    val name: String,
    val versionName: String,
    val versionCode: Long,
    val libVersion: Double,
    val lang: String,
    val contentWarning: String,
    val isShared: Boolean,
    val sources: List<SourceDto>,
)

@Serializable
data class NotLoadedExtensionDto(
    val pkgName: String,
    val name: String,
    val versionName: String,
    val versionCode: Long,
    val reason: String,
)

@Serializable
data class SourceDto(
    val id: String,
    val name: String,
    val lang: String,
    val supportsLatest: Boolean,
    val isConfigurable: Boolean,
    val baseUrl: String? = null,
    val enabled: Boolean,
)

@Serializable
data class FiltersResponse(
    val sourceId: String,
    val filters: List<FilterDto>,
)

@Serializable
data class FilterDto(
    val index: Int,
    val type: String,
    val name: String,
    val values: List<String> = emptyList(),
    val textValue: String? = null,
    val boolValue: Boolean? = null,
    val intValue: Int? = null,
    val sortSelection: SortSelectionDto? = null,
    val children: List<FilterDto> = emptyList(),
)

@Serializable
data class SortSelectionDto(
    val index: Int,
    val ascending: Boolean,
)

@Serializable
data class FilterInputDto(
    val index: Int,
    val textValue: String? = null,
    val boolValue: Boolean? = null,
    val intValue: Int? = null,
    val sortSelection: SortSelectionDto? = null,
    val children: List<FilterInputDto> = emptyList(),
)

@Serializable
data class SourceSearchRequest(
    val query: String = "",
    val page: Int = 1,
    val filters: List<FilterInputDto> = emptyList(),
)

@Serializable
data class MultiSearchRequest(
    val query: String,
    val sourceIds: List<String> = emptyList(),
    val page: Int = 1,
)

@Serializable
data class MultiSearchResponse(
    val query: String,
    val page: Int,
    val results: List<SourceSearchResultDto>,
)

@Serializable
data class SourceSearchResultDto(
    val sourceId: String,
    val sourceName: String,
    val lang: String,
    val mangas: List<MangaSummaryDto> = emptyList(),
    val hasNextPage: Boolean = false,
    val error: String? = null,
)

@Serializable
data class MangasPageDto(
    val sourceId: String,
    val page: Int,
    val hasNextPage: Boolean,
    val mangas: List<MangaSummaryDto>,
)

@Serializable
data class MangaSummaryDto(
    val url: String,
    val title: String,
    val thumbnailUrl: String? = null,
    val thumbnailProxyPath: String? = null,
)

@Serializable
data class MangaDetailsRequest(
    val url: String,
    val title: String = "",
)

@Serializable
data class MangaDetailsDto(
    val sourceId: String,
    val url: String,
    val title: String,
    val artist: String? = null,
    val author: String? = null,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val status: Int,
    val thumbnailUrl: String? = null,
    val thumbnailProxyPath: String? = null,
    val initialized: Boolean,
    val updateStrategy: String,
    val memo: Map<String, JsonElement> = emptyMap(),
)

@Serializable
data class ChaptersResponse(
    val sourceId: String,
    val mangaUrl: String,
    val chapters: List<ChapterDto>,
)

@Serializable
data class ChapterDto(
    val url: String,
    val name: String,
    val chapterNumber: Float,
    val scanlator: String? = null,
    val dateUpload: Long,
    val memo: Map<String, JsonElement> = emptyMap(),
)

@Serializable
data class PagesRequest(
    val url: String,
    val name: String = "",
    val chapterNumber: Float = -1f,
    val mangaUrl: String? = null,
)

@Serializable
data class PagesResponse(
    val sourceId: String,
    val chapterUrl: String,
    val pages: List<PageDto>,
)

@Serializable
data class PageDto(
    val index: Int,
    val number: Int,
    val pageUrl: String,
    val imageUrl: String? = null,
    val proxyPath: String? = null,
)
