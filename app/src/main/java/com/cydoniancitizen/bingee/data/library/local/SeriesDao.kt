package com.cydoniancitizen.bingee.data.library.local

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import java.time.Instant
import kotlinx.coroutines.flow.Flow

internal data class StoredSeasonEpisodes(val season: SeasonEntity, val episodes: List<EpisodeEntity>)

internal data class EpisodeWithMediaIdRow(
    @Embedded val episode: EpisodeEntity,
    @ColumnInfo(name = "local_media_id") val localMediaId: Long
)

@Dao
internal abstract class SeriesDao {
    @Transaction
    @Query(
        """
        SELECT seasons.*
        FROM seasons
        INNER JOIN media_entries USING(local_media_id)
        INNER JOIN external_refs USING(local_media_id)
        WHERE external_refs.source = :source
          AND external_refs.media_type = 'SERIES'
          AND external_refs.external_id = :seriesExternalId
        ORDER BY seasons.season_number
        """
    )
    abstract fun observeSeriesSeasons(
        source: MediaSource,
        seriesExternalId: String
    ): Flow<List<SeasonWithEpisodesRelation>>

    @Query(
        """
        SELECT * FROM seasons
        WHERE source = :source AND external_id = :seasonExternalId
        LIMIT 1
        """
    )
    abstract suspend fun getSeason(source: MediaSource, seasonExternalId: String): SeasonEntity?

    @Query(
        """
        SELECT seasons.*
        FROM seasons
        INNER JOIN external_refs USING(local_media_id)
        WHERE external_refs.source = :source
          AND external_refs.media_type = 'SERIES'
          AND external_refs.external_id = :seriesExternalId
          AND seasons.season_number = :seasonNumber
        LIMIT 1
        """
    )
    abstract suspend fun getSeasonForSeries(
        source: MediaSource,
        seriesExternalId: String,
        seasonNumber: Int
    ): SeasonEntity?

    @Query(
        """
        SELECT media_entries.*
        FROM media_entries
        INNER JOIN external_refs USING(local_media_id)
        WHERE external_refs.source = :source
          AND external_refs.media_type = 'SERIES'
          AND external_refs.external_id = :externalId
        LIMIT 1
        """
    )
    protected abstract suspend fun getMedia(source: MediaSource, externalId: String): MediaEntity?

    @Query(
        """
        SELECT * FROM seasons
        WHERE local_media_id = :localMediaId AND season_number = :seasonNumber
        LIMIT 1
        """
    )
    protected abstract suspend fun getSeasonByNumber(localMediaId: Long, seasonNumber: Int): SeasonEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertSeason(season: SeasonEntity): Long

    @Update(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun updateSeason(season: SeasonEntity)

    @Query(
        """
        SELECT * FROM episodes
        WHERE source = :source AND external_id = :externalId
        LIMIT 1
        """
    )
    protected abstract suspend fun getEpisode(source: MediaSource, externalId: String): EpisodeEntity?

    suspend fun getEpisodeForImport(source: MediaSource, externalId: String): EpisodeEntity? =
        getEpisode(source, externalId)

    @Query("SELECT * FROM episodes WHERE local_season_id = :localSeasonId")
    protected abstract suspend fun getEpisodesForSeason(localSeasonId: Long): List<EpisodeEntity>

    @Query(
        """
        SELECT episodes.*, seasons.local_media_id
        FROM episodes
        INNER JOIN seasons USING(local_season_id)
        WHERE episodes.source = :source AND episodes.external_id IN (:externalIds)
        """
    )
    protected abstract suspend fun getEpisodesWithMediaByExternalIds(
        source: MediaSource,
        externalIds: List<String>
    ): List<EpisodeWithMediaIdRow>

    @Query("SELECT local_episode_id FROM episode_watch_progress WHERE local_episode_id IN (:localEpisodeIds)")
    protected abstract suspend fun getWatchedEpisodeIds(localEpisodeIds: List<Long>): List<Long>

    @Query("UPDATE episodes SET episode_number = -local_episode_id WHERE local_episode_id IN (:localEpisodeIds)")
    protected abstract suspend fun parkEpisodeNumbers(localEpisodeIds: List<Long>)

    @Query("DELETE FROM episodes WHERE local_episode_id IN (:localEpisodeIds)")
    protected abstract suspend fun deleteEpisodesByIds(localEpisodeIds: List<Long>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertEpisodes(episodes: List<EpisodeEntity>): List<Long>

    @Update(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun updateEpisodes(episodes: List<EpisodeEntity>)

    @Query(
        """
        UPDATE seasons
        SET episodes_fetched_at = :fetchedAt, episodes_language = :language,
            is_known_empty = (external_id IS NOT NULL AND episode_count = 0 AND NOT EXISTS (
                SELECT 1 FROM episodes WHERE episodes.local_season_id = :localSeasonId
            ))
        WHERE local_season_id = :localSeasonId
        """
    )
    protected abstract suspend fun updateEpisodesFetchedAt(localSeasonId: Long, fetchedAt: Instant, language: String?)

    @Transaction
    open suspend fun upsertSeasonSummaries(
        source: MediaSource,
        seriesExternalId: String,
        summaries: List<SeasonEntity>
    ) {
        val media = checkNotNull(getMedia(source, seriesExternalId)) { "Series metadata must exist before seasons" }
        check(media.mediaType == MediaType.SERIES) { "Season metadata requires a TV series" }
        summaries.forEach { upsertSeason(media.localMediaId, it) }
    }

    @Transaction
    open suspend fun storeSeasonEpisodes(
        source: MediaSource,
        seriesExternalId: String,
        season: SeasonEntity,
        episodes: List<EpisodeEntity>,
        fetchedAt: Instant,
        language: String? = null
    ): StoredSeasonEpisodes {
        val media = checkNotNull(getMedia(source, seriesExternalId)) { "Series metadata is missing" }
        check(media.mediaType == MediaType.SERIES) { "Episode metadata requires a TV series" }
        val storedSeason = upsertSeason(media.localMediaId, season)

        val normalizedByRef = linkedMapOf<String, EpisodeEntity>()
        val incomingByNumber = hashMapOf<Int, String>()
        episodes.forEach { candidate ->
            check(candidate.source == storedSeason.source) { "Episode provider differs from season provider" }
            val existingSameRef = normalizedByRef[candidate.externalId]
            if (existingSameRef != null) {
                check(existingSameRef.episodeNumber == candidate.episodeNumber) {
                    "Episode identity conflicts with its season number"
                }
            }
            val existingSameNumber = incomingByNumber[candidate.episodeNumber]
            if (existingSameNumber != null) {
                check(existingSameNumber == candidate.externalId) {
                    "Episode identity conflicts with its season number"
                }
            }
            normalizedByRef[candidate.externalId] = candidate
            incomingByNumber[candidate.episodeNumber] = candidate.externalId
        }
        val incoming = normalizedByRef.values.toList()

        val storedInSeason = getEpisodesForSeason(storedSeason.localSeasonId)
        val referencedRows = incoming
            .map { it.externalId }
            .chunked(SQLITE_BIND_CHUNK_SIZE)
            .flatMap { chunk -> getEpisodesWithMediaByExternalIds(storedSeason.source, chunk) }
        referencedRows.forEach { row ->
            check(row.localMediaId == media.localMediaId) {
                "Episode provider identity belongs to another series"
            }
        }

        // Reconcile strictly by verified provider identity (source, external_id) within the same series.
        // Never reassign an existing watched episode's external_id based solely on episode_number.
        val existingByRef = linkedMapOf<String, EpisodeEntity>()
        storedInSeason.forEach { existingByRef[it.externalId] = it }
        referencedRows.forEach { existingByRef[it.episode.externalId] = it.episode }

        val collidingUnmatched = storedInSeason.filter { occupant ->
            occupant.externalId !in normalizedByRef && occupant.episodeNumber in incomingByNumber
        }
        if (collidingUnmatched.isNotEmpty()) {
            val watchedColliding = collidingUnmatched
                .map { it.localEpisodeId }
                .chunked(SQLITE_BIND_CHUNK_SIZE)
                .flatMap { chunk -> getWatchedEpisodeIds(chunk) }
            check(watchedColliding.isEmpty()) {
                "Episode identity conflicts with its season number"
            }
            // Safe to drop stale unwatched cache rows occupying a target number; no personal progress exists.
            collidingUnmatched
                .map { it.localEpisodeId }
                .chunked(SQLITE_BIND_CHUNK_SIZE)
                .forEach { chunk -> deleteEpisodesByIds(chunk) }
        }

        val updates = mutableListOf<EpisodeEntity>()
        val inserts = mutableListOf<EpisodeEntity>()
        val idsToPark = mutableListOf<Long>()
        incoming.forEach { candidate ->
            val existing = existingByRef[candidate.externalId]
            if (existing == null) {
                inserts += candidate.copy(localEpisodeId = 0, localSeasonId = storedSeason.localSeasonId)
            } else {
                val target = candidate.copy(
                    localEpisodeId = existing.localEpisodeId,
                    localSeasonId = storedSeason.localSeasonId,
                    title = candidate.title ?: existing.title
                )
                if (existing.localSeasonId == storedSeason.localSeasonId &&
                    existing.episodeNumber != candidate.episodeNumber
                ) {
                    idsToPark += existing.localEpisodeId
                }
                updates += target
            }
        }

        // Park renumbered rows to unique negative numbers before applying target numbers to avoid UNIQUE swaps.
        idsToPark.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { chunk -> parkEpisodeNumbers(chunk) }
        if (updates.isNotEmpty()) updateEpisodes(updates)

        val insertedByRef = hashMapOf<String, EpisodeEntity>()
        if (inserts.isNotEmpty()) {
            val ids = insertEpisodes(inserts)
            inserts.forEachIndexed { index, entity ->
                val persisted = entity.copy(localEpisodeId = ids[index])
                insertedByRef[persisted.externalId] = persisted
            }
        }
        val updatedByRef = updates.associateBy { it.externalId }
        val resultEpisodes = incoming.map { candidate ->
            updatedByRef[candidate.externalId] ?: checkNotNull(insertedByRef[candidate.externalId])
        }

        updateEpisodesFetchedAt(storedSeason.localSeasonId, fetchedAt, language)
        val remainingCount = storedInSeason.count { it.externalId !in normalizedByRef } - collidingUnmatched.size
        return StoredSeasonEpisodes(
            season = storedSeason.copy(
                episodesFetchedAt = fetchedAt,
                episodesLanguage = language,
                isKnownEmpty = storedSeason.externalId != null &&
                    storedSeason.episodeCount == 0 &&
                    remainingCount <= 0 &&
                    incoming.isEmpty()
            ),
            episodes = resultEpisodes
        )
    }

    private suspend fun upsertSeason(localMediaId: Long, candidate: SeasonEntity): SeasonEntity {
        val byRef = candidate.externalId?.let { externalId ->
            getSeason(candidate.source, externalId)
        }
        val byNumber = getSeasonByNumber(localMediaId, candidate.seasonNumber)
        check(byRef == null || byRef.localMediaId == localMediaId) {
            "Season provider identity belongs to another series"
        }
        check(byRef == null || byNumber == null || byRef.localSeasonId == byNumber.localSeasonId) {
            "Season identity conflicts with its series number"
        }
        val existing = byRef ?: byNumber
        return if (existing == null) {
            val id = insertSeason(candidate.copy(localSeasonId = 0, localMediaId = localMediaId))
            candidate.copy(localSeasonId = id, localMediaId = localMediaId)
        } else {
            val resolvedExternalId = candidate.externalId ?: existing.externalId
            val updated = candidate.copy(
                localSeasonId = existing.localSeasonId,
                localMediaId = localMediaId,
                externalId = resolvedExternalId,
                episodesFetchedAt = candidate.episodesFetchedAt ?: existing.episodesFetchedAt,
                episodesLanguage = candidate.episodesLanguage ?: existing.episodesLanguage,
                isKnownEmpty = existing.isKnownEmpty && candidate.episodeCount == 0 &&
                    resolvedExternalId != null && resolvedExternalId == existing.externalId
            )
            updateSeason(updated)
            updated
        }
    }

    private companion object {
        const val SQLITE_BIND_CHUNK_SIZE = 500
    }
}
