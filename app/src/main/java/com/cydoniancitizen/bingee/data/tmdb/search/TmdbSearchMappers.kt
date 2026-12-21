package com.cydoniancitizen.bingee.data.tmdb.search

import com.cydoniancitizen.bingee.core.model.ExternalMediaRef
import com.cydoniancitizen.bingee.core.model.MediaSearchPage
import com.cydoniancitizen.bingee.core.model.MediaSearchQuery
import com.cydoniancitizen.bingee.core.model.MediaSearchResult
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.data.tmdb.TmdbImageUrlResolver
import com.cydoniancitizen.bingee.data.tmdb.distinctOriginalTitle
import com.cydoniancitizen.bingee.data.tmdb.normalizedOptional
import com.cydoniancitizen.bingee.data.tmdb.parseTmdbDate
import com.cydoniancitizen.bingee.data.tmdb.preferredTmdbTitle

internal object TmdbMovieSearchMapper {
    fun map(response: TmdbMovieSearchResponseDto, requestedPage: Int): MediaSearchPage = page(
        requestedPage = requestedPage,
        providerPage = response.page,
        providerTotalPages = response.totalPages,
        providerTotalResults = response.totalResults,
        results = response.results.orEmpty().mapNotNull(::mapResult)
    )

    fun mapResult(dto: TmdbMovieSearchResultDto): MediaSearchResult? {
        val id = dto.id?.takeIf { it > 0 } ?: return null
        val title = preferredTmdbTitle(dto.title, dto.originalTitle) ?: return null
        return MediaSearchResult(
            externalRef = ExternalMediaRef(MediaSource.TMDB, id.toString()),
            mediaType = MediaType.MOVIE,
            title = title,
            originalTitle = distinctOriginalTitle(title, dto.originalTitle),
            posterUrl = TmdbImageUrlResolver.listPoster(dto.posterPath),
            releaseDate = parseTmdbDate(dto.releaseDate),
            overview = dto.overview.normalizedOptional()
        )
    }
}

internal object TmdbTvSearchMapper {
    fun map(response: TmdbTvSearchResponseDto, requestedPage: Int): MediaSearchPage = page(
        requestedPage = requestedPage,
        providerPage = response.page,
        providerTotalPages = response.totalPages,
        providerTotalResults = response.totalResults,
        results = response.results.orEmpty().mapNotNull(::mapResult)
    )

    fun mapResult(dto: TmdbTvSearchResultDto): MediaSearchResult? {
        val id = dto.id?.takeIf { it > 0 } ?: return null
        val title = preferredTmdbTitle(dto.name, dto.originalName) ?: return null
        return MediaSearchResult(
            externalRef = ExternalMediaRef(MediaSource.TMDB, id.toString()),
            mediaType = MediaType.SERIES,
            title = title,
            originalTitle = distinctOriginalTitle(title, dto.originalName),
            posterUrl = TmdbImageUrlResolver.listPoster(dto.posterPath),
            releaseDate = parseTmdbDate(dto.firstAirDate),
            overview = dto.overview.normalizedOptional()
        )
    }
}

private fun page(
    requestedPage: Int,
    providerPage: Int?,
    providerTotalPages: Int?,
    providerTotalResults: Int?,
    results: List<MediaSearchResult>
): MediaSearchPage {
    val currentPage = providerPage?.takeIf { it in 1..MediaSearchQuery.MAX_PAGE } ?: requestedPage
    val totalPages = providerTotalPages
        ?.coerceIn(currentPage, MediaSearchQuery.MAX_PAGE)
        ?: currentPage
    return MediaSearchPage(
        results = results,
        page = currentPage,
        totalPages = totalPages,
        totalResults = providerTotalResults?.coerceAtLeast(0) ?: results.size
    )
}
