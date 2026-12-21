package com.cydoniancitizen.bingee.core.model

import java.time.Instant
import java.time.LocalDate

sealed interface EpisodeWatchState {
    data object Unwatched : EpisodeWatchState

    data class Watched(val watchedAt: Instant) : EpisodeWatchState

    data object Unavailable : EpisodeWatchState
}

data class TrackedEpisode(val episode: Episode, val watchState: EpisodeWatchState)

data class SeasonProgress(val watchedEpisodes: Int, val trackableEpisodes: Int, val isComplete: Boolean) {
    init {
        require(watchedEpisodes >= 0) { "Watched episode count must not be negative" }
        require(trackableEpisodes >= 0) { "Trackable episode count must not be negative" }
        require(watchedEpisodes <= trackableEpisodes) { "Watched episodes cannot exceed trackable episodes" }
        require(isComplete == (trackableEpisodes > 0 && watchedEpisodes == trackableEpisodes)) {
            "Season completion must be derived from episode counts"
        }
    }

    val fraction: Float get() = if (trackableEpisodes == 0) 0f else watchedEpisodes.toFloat() / trackableEpisodes

    companion object {
        val EMPTY = SeasonProgress(0, 0, false)
    }
}

enum class SeriesMetadataState {
    /** No provider regular-season metadata is stored yet (e.g. personal-only restore before sync). */
    MISSING,

    /** Provider regular-season metadata exists, but episode coverage is incomplete. */
    INCOMPLETE,

    /** Provider regular-season metadata and episode coverage are complete. */
    COMPLETE
}

data class SeriesProgress(
    val watchedEpisodes: Int,
    val trackableEpisodes: Int,
    val completedSeasons: Int,
    val trackableSeasons: Int,
    val isComplete: Boolean,
    val watchedDate: LocalDate? = null,
    val lastWatchedAt: Instant? = null,
    val nextEpisode: EpisodePosition? = null,
    val metadataState: SeriesMetadataState = SeriesMetadataState.COMPLETE,
    val hasExplicitCompletion: Boolean = false
) {
    init {
        require(watchedEpisodes in 0..trackableEpisodes) { "Invalid series episode counts" }
        require(completedSeasons in 0..trackableSeasons) { "Invalid series season counts" }
        require(
            !isComplete || (
                watchedEpisodes == trackableEpisodes && (trackableEpisodes > 0 || hasExplicitCompletion)
                )
        ) {
            "Completed series must have all trackable regular episodes watched or explicit completion"
        }
    }

    val fraction: Float get() = if (trackableEpisodes == 0) 0f else watchedEpisodes.toFloat() / trackableEpisodes

    companion object {
        val EMPTY = SeriesProgress(0, 0, 0, 0, false, null, metadataState = SeriesMetadataState.MISSING)
    }
}

sealed interface MovieWatchState {
    data object Unwatched : MovieWatchState

    data class Watched(val watchedAt: Instant, val watchedDate: LocalDate? = null) : MovieWatchState
}

sealed interface LibraryProgress {
    data object Unavailable : LibraryProgress

    data class Movie(val state: MovieWatchState) : LibraryProgress

    data class Series(val progress: SeriesProgress) : LibraryProgress
}

fun deriveEpisodeWatchState(episode: Episode, watchedAt: Instant?, today: LocalDate): EpisodeWatchState = when {
    episode.airDate?.isAfter(today) == true -> EpisodeWatchState.Unavailable
    watchedAt != null -> EpisodeWatchState.Watched(watchedAt)
    else -> EpisodeWatchState.Unwatched
}

fun deriveSeasonProgress(episodes: List<TrackedEpisode>): SeasonProgress {
    val trackable = episodes.filterNot { it.watchState == EpisodeWatchState.Unavailable }
    val watched = trackable.count { it.watchState is EpisodeWatchState.Watched }
    return SeasonProgress(watched, trackable.size, trackable.isNotEmpty() && watched == trackable.size)
}

fun resolveSeriesMetadataState(hasProviderMetadata: Boolean, hasSufficientCoverage: Boolean): SeriesMetadataState =
    when {
        !hasProviderMetadata -> SeriesMetadataState.MISSING
        hasSufficientCoverage -> SeriesMetadataState.COMPLETE
        else -> SeriesMetadataState.INCOMPLETE
    }

fun deriveSeriesProgress(
    seasons: List<CachedSeason>,
    hasExplicitCompletion: Boolean = false,
    hasProviderDetails: Boolean = false
): SeriesProgress {
    val regular = seasons.filter { it.season.seasonNumber > 0 }
    val hasProviderRegularSeasons = regular.any { it.season.externalRef != null }
    val hasProviderMetadata = hasProviderDetails || seasons.any { it.season.externalRef != null }
    val hasSufficientCoverage = hasProviderRegularSeasons && regular.all(CachedSeason::hasSufficientEpisodeCoverage)
    val metadataState = resolveSeriesMetadataState(hasProviderMetadata, hasSufficientCoverage)
    val trackable = regular.filter { it.progress.trackableEpisodes > 0 }
    val watched = trackable.sumOf { it.progress.watchedEpisodes }
    val total = trackable.sumOf { it.progress.trackableEpisodes }
    val complete = trackable.count { it.hasSufficientEpisodeCoverage() && it.progress.isComplete }
    return SeriesProgress(
        watchedEpisodes = watched,
        trackableEpisodes = total,
        completedSeasons = complete,
        trackableSeasons = trackable.size,
        isComplete = isSeriesComplete(
            watchedEpisodes = watched,
            trackableEpisodes = total,
            hasSufficientCoverage = hasSufficientCoverage,
            metadataState = metadataState,
            hasExplicitCompletion = hasExplicitCompletion
        ),
        metadataState = metadataState,
        hasExplicitCompletion = hasExplicitCompletion
    )
}

fun isSeriesComplete(
    watchedEpisodes: Int,
    trackableEpisodes: Int,
    hasSufficientCoverage: Boolean,
    metadataState: SeriesMetadataState = if (hasSufficientCoverage) {
        SeriesMetadataState.COMPLETE
    } else {
        SeriesMetadataState.INCOMPLETE
    },
    hasExplicitCompletion: Boolean = false
): Boolean = (trackableEpisodes > 0 && watchedEpisodes == trackableEpisodes && hasSufficientCoverage) ||
    (hasExplicitCompletion && metadataState == SeriesMetadataState.MISSING && watchedEpisodes == trackableEpisodes)

/**
 * Every episode the provider declares for the season is stored. Episode rows come only from provider
 * season data or a validated backup of it, so a positive declared count matched by stored rows is the
 * proof, and a restored season keeps it offline. A declared zero may mean unknown, so an empty season
 * needs portable evidence from an empty season response. Freshness plays no part: the LibraryDao and WatchProgressDao coverage
 * SQL mirrors this rule.
 */
fun CachedSeason.hasSufficientEpisodeCoverage(): Boolean =
    season.externalRef != null && episodes.size == season.episodeCount && (season.episodeCount > 0 || isKnownEmpty)
