package com.cydoniancitizen.bingee.data.library.local

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.core.model.isSeriesComplete
import com.cydoniancitizen.bingee.core.model.isValid
import com.cydoniancitizen.bingee.core.model.resolveSeriesMetadataState
import com.cydoniancitizen.bingee.core.model.validateWatchedDate
import com.cydoniancitizen.bingee.domain.policy.ViewingDatePolicy
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.Flow

internal enum class ProgressWriteOutcome {
    SUCCESS,
    UNCHANGED,
    NOT_FOUND,
    NOT_IN_LIBRARY,
    NOT_TRACKABLE,
    INCOMPLETE,
    MEDIA_TYPE_MISMATCH
}

internal data class MovieProgressRow(
    @ColumnInfo(name = "media_type") val mediaType: MediaType,
    @ColumnInfo(name = "watched_at") val watchedAt: Instant?,
    @ColumnInfo(name = "watched_date") val watchedDate: LocalDate?
)

internal data class SeriesCompletionRow(
    @ColumnInfo(name = "watched_episodes") val watchedEpisodes: Int,
    @ColumnInfo(name = "trackable_episodes") val trackableEpisodes: Int,
    @ColumnInfo(name = "has_provider_metadata") val hasProviderMetadata: Boolean,
    @ColumnInfo(name = "has_sufficient_coverage") val hasSufficientCoverage: Boolean
) {
    val isComplete: Boolean
        get() = isSeriesComplete(watchedEpisodes, trackableEpisodes, hasSufficientCoverage)

    fun isCompleteWithExplicit(hasExplicitCompletion: Boolean): Boolean = isSeriesComplete(
        watchedEpisodes = watchedEpisodes,
        trackableEpisodes = trackableEpisodes,
        hasSufficientCoverage = hasSufficientCoverage,
        metadataState = resolveSeriesMetadataState(hasProviderMetadata, hasSufficientCoverage),
        hasExplicitCompletion = hasExplicitCompletion
    )
}

@Dao
internal abstract class WatchProgressDao {
    @Query(
        """
        SELECT media_entries.media_type,
               movie_watch_progress.watched_at,
               movie_watch_progress.watched_date
        FROM media_entries
        INNER JOIN external_refs USING(local_media_id)
        LEFT JOIN movie_watch_progress USING(local_media_id)
        WHERE external_refs.source = :source
          AND external_refs.media_type = 'MOVIE'
          AND external_refs.external_id = :externalId
        LIMIT 1
        """
    )
    abstract fun observeMovieProgress(source: MediaSource, externalId: String): Flow<MovieProgressRow?>

    @Query(
        """
        SELECT episodes.*
        FROM episodes
        WHERE source = :source AND external_id = :externalId
        LIMIT 1
        """
    )
    protected abstract suspend fun getEpisode(source: MediaSource, externalId: String): EpisodeEntity?

    @Query(
        """
        SELECT * FROM seasons
        WHERE source = :source AND external_id = :externalId
        LIMIT 1
        """
    )
    protected abstract suspend fun getSeason(source: MediaSource, externalId: String): SeasonEntity?

    @Query(
        """
        SELECT media_entries.*
        FROM media_entries
        INNER JOIN external_refs USING(local_media_id)
        WHERE external_refs.source = :source
          AND external_refs.media_type = :mediaType
          AND external_refs.external_id = :externalId
        LIMIT 1
        """
    )
    protected abstract suspend fun getMedia(source: MediaSource, mediaType: MediaType, externalId: String): MediaEntity?

    @Query(
        """
        SELECT local_episode_id FROM episodes
        WHERE local_season_id = :localSeasonId
          AND (air_date IS NULL OR air_date <= :today)
        """
    )
    protected abstract suspend fun getTrackableEpisodeIds(localSeasonId: Long, today: LocalDate): List<Long>

    @Query(
        """
        SELECT episodes.local_episode_id
        FROM episodes
        INNER JOIN seasons USING(local_season_id)
        WHERE seasons.local_media_id = :localMediaId
          AND seasons.season_number > 0
          AND (
              seasons.season_number < :seasonNumber
              OR (seasons.season_number = :seasonNumber AND episodes.episode_number < :episodeNumber)
          )
          AND (episodes.air_date IS NULL OR episodes.air_date <= :today)
        """
    )
    protected abstract suspend fun getTrackableEpisodeIdsBefore(
        localMediaId: Long,
        seasonNumber: Int,
        episodeNumber: Int,
        today: LocalDate
    ): List<Long>

    @Query("SELECT * FROM movie_watch_progress WHERE local_media_id = :localMediaId")
    protected abstract suspend fun getMovieProgressByMediaId(localMediaId: Long): MovieWatchProgressEntity?

    @Query("SELECT * FROM series_watch_progress WHERE local_media_id = :localMediaId")
    protected abstract suspend fun getSeriesProgressByMediaId(localMediaId: Long): SeriesWatchProgressEntity?

    @Query(
        """
        SELECT
            (
                SELECT COUNT(*)
                FROM episodes
                INNER JOIN seasons USING(local_season_id)
                WHERE seasons.local_media_id = :localMediaId
                  AND seasons.season_number > 0
                  AND (episodes.air_date IS NULL OR episodes.air_date <= :today)
            ) AS trackable_episodes,
            (
                SELECT COUNT(*)
                FROM episodes
                INNER JOIN seasons USING(local_season_id)
                INNER JOIN episode_watch_progress USING(local_episode_id)
                WHERE seasons.local_media_id = :localMediaId
                  AND seasons.season_number > 0
                  AND (episodes.air_date IS NULL OR episodes.air_date <= :today)
            ) AS watched_episodes,
            CASE WHEN EXISTS (
                SELECT 1
                FROM media_details
                WHERE media_details.local_media_id = :localMediaId
                  AND media_details.details_fetched_at IS NOT NULL
            ) OR EXISTS (
                SELECT 1
                FROM seasons
                WHERE seasons.local_media_id = :localMediaId
                  AND seasons.external_id IS NOT NULL
            ) THEN 1 ELSE 0 END AS has_provider_metadata,
            CASE WHEN EXISTS (
                SELECT 1
                FROM seasons
                WHERE seasons.local_media_id = :localMediaId
                  AND seasons.season_number > 0
                  AND seasons.external_id IS NOT NULL
            ) AND NOT EXISTS (
                SELECT 1
                FROM seasons
                WHERE seasons.local_media_id = :localMediaId
                  AND seasons.season_number > 0
                  AND (
                      seasons.external_id IS NULL
                      OR seasons.episode_count != (
                          SELECT COUNT(*) FROM episodes
                          WHERE episodes.local_season_id = seasons.local_season_id
                      )
                      OR (seasons.episode_count = 0 AND seasons.is_known_empty = 0)
                  )
            ) THEN 1 ELSE 0 END AS has_sufficient_coverage
        """
    )
    protected abstract suspend fun getSeriesCompletion(localMediaId: Long, today: LocalDate): SeriesCompletionRow

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertEpisodeProgress(progress: EpisodeWatchProgressEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertEpisodeProgress(progress: List<EpisodeWatchProgressEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun insertMovieProgress(progress: MovieWatchProgressEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun insertSeriesProgress(progress: SeriesWatchProgressEntity): Long

    @Query("DELETE FROM episode_watch_progress WHERE local_episode_id = :localEpisodeId")
    protected abstract suspend fun deleteEpisodeProgress(localEpisodeId: Long)

    @Query(
        """
        DELETE FROM episode_watch_progress
        WHERE local_episode_id IN (
            SELECT local_episode_id FROM episodes WHERE local_season_id = :localSeasonId
        )
        """
    )
    protected abstract suspend fun deleteSeasonProgress(localSeasonId: Long)

    @Query("DELETE FROM movie_watch_progress WHERE local_media_id = :localMediaId")
    protected abstract suspend fun deleteMovieProgress(localMediaId: Long)

    @Query("DELETE FROM series_watch_progress WHERE local_media_id = :localMediaId")
    protected abstract suspend fun deleteSeriesProgress(localMediaId: Long)

    @Transaction
    open suspend fun markEpisodeWatched(
        source: MediaSource,
        externalId: String,
        today: LocalDate,
        watchedAt: Instant,
        undoToken: String? = null
    ): ProgressWriteOutcome {
        val episode = getEpisode(source, externalId) ?: return ProgressWriteOutcome.NOT_FOUND
        if (episode.airDate?.isAfter(today) == true) return ProgressWriteOutcome.NOT_TRACKABLE
        val inserted = insertEpisodeProgress(EpisodeWatchProgressEntity(episode.localEpisodeId, watchedAt, undoToken))
        if (inserted == -1L) return ProgressWriteOutcome.UNCHANGED
        reconcileSeriesCompletion(episode.localSeasonId, today, watchedAt)
        return ProgressWriteOutcome.SUCCESS
    }

    @Transaction
    open suspend fun markEpisodeUnwatched(source: MediaSource, externalId: String): ProgressWriteOutcome {
        val episode = getEpisode(source, externalId) ?: return ProgressWriteOutcome.NOT_FOUND
        deleteEpisodeProgress(episode.localEpisodeId)
        clearRegularSeriesCompletion(episode.localSeasonId)
        return ProgressWriteOutcome.SUCCESS
    }

    @Query("DELETE FROM episode_watch_progress WHERE local_episode_id = :localEpisodeId AND undo_token = :token")
    protected abstract suspend fun deleteOwnedEpisodeProgress(localEpisodeId: Long, token: String): Int

    @Transaction
    open suspend fun undoEpisodeWatch(source: MediaSource, externalId: String, token: String): ProgressWriteOutcome {
        val episode = getEpisode(source, externalId) ?: return ProgressWriteOutcome.UNCHANGED
        if (deleteOwnedEpisodeProgress(episode.localEpisodeId, token) == 0) return ProgressWriteOutcome.UNCHANGED
        clearRegularSeriesCompletion(episode.localSeasonId)
        return ProgressWriteOutcome.SUCCESS
    }

    private suspend fun clearRegularSeriesCompletion(localSeasonId: Long) {
        getSeasonByLocalId(localSeasonId)
            ?.takeIf { it.seasonNumber > 0 }
            ?.let { deleteSeriesProgress(it.localMediaId) }
    }

    @Query(
        """
        UPDATE episode_watch_progress SET watched_at = :edited, undo_token = NULL
        WHERE local_episode_id = :localEpisodeId AND watched_at = :expected
        """
    )
    protected abstract suspend fun updateEpisodeWatchedAt(localEpisodeId: Long, expected: Instant, edited: Instant): Int

    @Transaction
    open suspend fun setEpisodeWatchedDate(
        source: MediaSource,
        externalId: String,
        watchedDate: LocalDate,
        expectedWatchedAt: Instant,
        today: LocalDate,
        zoneId: ZoneId
    ): ProgressWriteOutcome {
        val episode = getEpisode(source, externalId) ?: return ProgressWriteOutcome.NOT_FOUND
        if (!validateWatchedDate(watchedDate, episode.airDate, today).isValid()) return ProgressWriteOutcome.INCOMPLETE
        val edited = ViewingDatePolicy.withEpisodeDate(expectedWatchedAt, watchedDate, zoneId)
            ?: return ProgressWriteOutcome.INCOMPLETE
        // Date correction does not change coverage or the separately recorded Series completion date.
        return if (updateEpisodeWatchedAt(episode.localEpisodeId, expectedWatchedAt, edited) == 1) {
            ProgressWriteOutcome.SUCCESS
        } else {
            ProgressWriteOutcome.INCOMPLETE
        }
    }

    @Transaction
    open suspend fun markSeasonWatched(
        source: MediaSource,
        externalId: String,
        today: LocalDate,
        watchedAt: Instant
    ): ProgressWriteOutcome {
        val season = getSeason(source, externalId) ?: return ProgressWriteOutcome.NOT_FOUND
        val progress = getTrackableEpisodeIds(season.localSeasonId, today)
            .map { EpisodeWatchProgressEntity(it, watchedAt) }
        if (progress.isNotEmpty()) insertEpisodeProgress(progress)
        reconcileSeriesCompletion(season.localSeasonId, today, watchedAt)
        return ProgressWriteOutcome.SUCCESS
    }

    /**
     * Marks every aired regular episode that precedes [externalId] in the same series, across earlier
     * seasons too. Only episodes already stored locally are reached. Watched rows keep their timestamp.
     */
    @Transaction
    open suspend fun markPreviousEpisodesWatched(
        source: MediaSource,
        externalId: String,
        today: LocalDate,
        watchedAt: Instant
    ): ProgressWriteOutcome {
        val episode = getEpisode(source, externalId) ?: return ProgressWriteOutcome.NOT_FOUND
        val season = getSeasonByLocalId(episode.localSeasonId) ?: return ProgressWriteOutcome.NOT_FOUND
        if (season.seasonNumber == 0) return ProgressWriteOutcome.NOT_TRACKABLE
        val progress = getTrackableEpisodeIdsBefore(
            season.localMediaId,
            season.seasonNumber,
            episode.episodeNumber,
            today
        )
            .map { EpisodeWatchProgressEntity(it, watchedAt) }
        if (progress.isNotEmpty()) insertEpisodeProgress(progress)
        reconcileSeriesCompletion(season.localSeasonId, today, watchedAt)
        return ProgressWriteOutcome.SUCCESS
    }

    @Transaction
    open suspend fun markSeasonUnwatched(source: MediaSource, externalId: String): ProgressWriteOutcome {
        val season = getSeason(source, externalId) ?: return ProgressWriteOutcome.NOT_FOUND
        deleteSeasonProgress(season.localSeasonId)
        if (season.seasonNumber > 0) deleteSeriesProgress(season.localMediaId)
        return ProgressWriteOutcome.SUCCESS
    }

    @Transaction
    open suspend fun markMovieWatched(
        source: MediaSource,
        externalId: String,
        watchedAt: Instant,
        watchedDate: LocalDate? = null
    ): ProgressWriteOutcome {
        val media = getMedia(source, MediaType.MOVIE, externalId) ?: return ProgressWriteOutcome.NOT_FOUND
        if (media.mediaType != MediaType.MOVIE) return ProgressWriteOutcome.MEDIA_TYPE_MISMATCH
        val existing = getMovieProgressByMediaId(media.localMediaId)
        val finalDate = watchedDate ?: existing?.watchedDate
        insertMovieProgress(MovieWatchProgressEntity(media.localMediaId, watchedAt, finalDate))
        return ProgressWriteOutcome.SUCCESS
    }

    @Transaction
    open suspend fun markMovieUnwatched(source: MediaSource, externalId: String): ProgressWriteOutcome {
        val media = getMedia(source, MediaType.MOVIE, externalId) ?: return ProgressWriteOutcome.NOT_FOUND
        if (media.mediaType != MediaType.MOVIE) return ProgressWriteOutcome.MEDIA_TYPE_MISMATCH
        deleteMovieProgress(media.localMediaId)
        return ProgressWriteOutcome.SUCCESS
    }

    @Transaction
    open suspend fun setMediaWatchedDate(
        source: MediaSource,
        mediaType: MediaType,
        externalId: String,
        watchedDate: LocalDate?,
        now: Instant,
        today: LocalDate? = null
    ): ProgressWriteOutcome {
        val media = getMedia(source, mediaType, externalId) ?: return ProgressWriteOutcome.NOT_FOUND
        if (today != null && !validateWatchedDate(watchedDate, media.releaseDate, today).isValid()) {
            return ProgressWriteOutcome.INCOMPLETE
        }
        if (media.mediaType == MediaType.MOVIE) {
            val existing = getMovieProgressByMediaId(media.localMediaId)
            if (existing != null) {
                insertMovieProgress(existing.copy(watchedDate = watchedDate))
            } else {
                insertMovieProgress(MovieWatchProgressEntity(media.localMediaId, now, watchedDate))
            }
        } else {
            val existing = getSeriesProgressByMediaId(media.localMediaId) ?: return ProgressWriteOutcome.INCOMPLETE
            val currentDate = today ?: now.atZone(ZoneId.systemDefault()).toLocalDate()
            if (!getSeriesCompletion(media.localMediaId, currentDate).isCompleteWithExplicit(true)) {
                return ProgressWriteOutcome.INCOMPLETE
            }
            insertSeriesProgress(existing.copy(watchedDate = watchedDate))
        }
        return ProgressWriteOutcome.SUCCESS
    }

    @Transaction
    open suspend fun reconcileSeriesCompletion(
        source: MediaSource,
        seriesExternalId: String,
        today: LocalDate,
        completedAt: Instant
    ) {
        val media = getMedia(source, MediaType.SERIES, seriesExternalId) ?: return
        reconcileSeriesCompletionByMediaId(media.localMediaId, today, completedAt)
    }

    private suspend fun reconcileSeriesCompletion(localSeasonId: Long, today: LocalDate, completedAt: Instant) {
        val season = getSeasonByLocalId(localSeasonId) ?: return
        if (season.seasonNumber == 0) return
        reconcileSeriesCompletionByMediaId(season.localMediaId, today, completedAt)
    }

    private suspend fun reconcileSeriesCompletionByMediaId(localMediaId: Long, today: LocalDate, completedAt: Instant) {
        if (getSeriesProgressByMediaId(localMediaId) != null) return
        if (getSeriesCompletion(localMediaId, today).isComplete) {
            insertSeriesProgress(SeriesWatchProgressEntity(localMediaId, completedAt = completedAt))
        }
    }

    @Query("SELECT * FROM seasons WHERE local_season_id = :localSeasonId LIMIT 1")
    protected abstract suspend fun getSeasonByLocalId(localSeasonId: Long): SeasonEntity?
}
