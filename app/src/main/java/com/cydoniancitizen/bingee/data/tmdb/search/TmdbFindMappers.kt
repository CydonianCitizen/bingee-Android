package com.cydoniancitizen.bingee.data.tmdb.search

import com.cydoniancitizen.bingee.core.model.ExternalMediaRef
import com.cydoniancitizen.bingee.core.model.MediaSearchResult
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.data.tmdb.TmdbImageUrlResolver
import com.cydoniancitizen.bingee.data.tmdb.normalizedOptional
import com.cydoniancitizen.bingee.data.tmdb.parseTmdbDate
import java.time.LocalDate

internal data class TmdbExternalIdMatches(
    val movies: List<MediaSearchResult>,
    val series: List<MediaSearchResult>,
    val episodes: List<TmdbExternalEpisode>
)

internal data class TmdbExternalEpisode(
    val externalRef: ExternalMediaRef,
    val seriesRef: ExternalMediaRef?,
    val seasonNumber: Int?,
    val episodeNumber: Int?,
    val title: String,
    val airDate: LocalDate?
)

internal object TmdbFindMapper {
    fun map(dto: TmdbFindResponseDto): TmdbExternalIdMatches = TmdbExternalIdMatches(
        movies = dto.movieResults.orEmpty().mapNotNull { movie ->
            val id = movie.id?.takeIf { it > 0 } ?: return@mapNotNull null
            val title = movie.title.normalizedOptional() ?: return@mapNotNull null
            MediaSearchResult(
                externalRef = ExternalMediaRef(MediaSource.TMDB, id.toString()),
                mediaType = MediaType.MOVIE,
                title = title,
                originalTitle = movie.originalTitle.normalizedOptional(),
                posterUrl = TmdbImageUrlResolver.listPoster(movie.posterPath),
                releaseDate = parseTmdbDate(movie.releaseDate),
                overview = movie.overview.normalizedOptional()
            )
        },
        series = dto.tvResults.orEmpty().mapNotNull { tv ->
            val id = tv.id?.takeIf { it > 0 } ?: return@mapNotNull null
            val title = tv.name.normalizedOptional() ?: return@mapNotNull null
            MediaSearchResult(
                externalRef = ExternalMediaRef(MediaSource.TMDB, id.toString()),
                mediaType = MediaType.SERIES,
                title = title,
                originalTitle = tv.originalName.normalizedOptional(),
                posterUrl = TmdbImageUrlResolver.listPoster(tv.posterPath),
                releaseDate = parseTmdbDate(tv.firstAirDate),
                overview = tv.overview.normalizedOptional()
            )
        },
        episodes = dto.episodeResults.orEmpty().mapNotNull { episode ->
            val id = episode.id?.takeIf { it > 0 } ?: return@mapNotNull null
            val title = episode.name.normalizedOptional() ?: return@mapNotNull null
            TmdbExternalEpisode(
                externalRef = ExternalMediaRef(MediaSource.TMDB, id.toString()),
                seriesRef = episode.showId?.takeIf { it > 0 }?.let {
                    ExternalMediaRef(MediaSource.TMDB, it.toString())
                },
                seasonNumber = episode.seasonNumber,
                episodeNumber = episode.episodeNumber,
                title = title,
                airDate = parseTmdbDate(episode.airDate)
            )
        }
    )
}
