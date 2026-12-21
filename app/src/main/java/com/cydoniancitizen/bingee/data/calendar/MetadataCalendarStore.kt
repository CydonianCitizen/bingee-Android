package com.cydoniancitizen.bingee.data.calendar

import androidx.room.withTransaction
import com.cydoniancitizen.bingee.core.model.ExternalMediaRef
import com.cydoniancitizen.bingee.core.model.MediaDetails
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.core.model.Season
import com.cydoniancitizen.bingee.data.details.toCacheWrite
import com.cydoniancitizen.bingee.data.importexport.RestoreGeneration
import com.cydoniancitizen.bingee.data.importexport.RestoreIdentity
import com.cydoniancitizen.bingee.data.library.local.BingeeDatabase
import com.cydoniancitizen.bingee.data.library.local.DetailsDao
import com.cydoniancitizen.bingee.data.library.local.ReleaseEventDao
import com.cydoniancitizen.bingee.data.library.local.SeriesDao
import com.cydoniancitizen.bingee.data.series.toEntity
import com.cydoniancitizen.bingee.data.tmdb.series.TmdbSeasonPayload
import com.cydoniancitizen.bingee.domain.calendar.CalendarDateSource
import java.time.Instant
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

internal interface MetadataCalendarStore {
    suspend fun storeDetails(
        reference: ExternalMediaRef,
        details: MediaDetails,
        seasons: List<Season>,
        fetchedAt: Instant,
        language: String?
    )

    suspend fun storeDetails(
        reference: ExternalMediaRef,
        details: MediaDetails,
        seasons: List<Season>,
        fetchedAt: Instant,
        language: String?,
        expectedGeneration: RestoreIdentity?
    ) = storeDetails(reference, details, seasons, fetchedAt, language)

    suspend fun storeSeason(seriesRef: ExternalMediaRef, payload: TmdbSeasonPayload, fetchedAt: Instant)

    suspend fun storeSeason(
        seriesRef: ExternalMediaRef,
        payload: TmdbSeasonPayload,
        fetchedAt: Instant,
        expectedGeneration: RestoreIdentity?
    ) = storeSeason(seriesRef, payload, fetchedAt)
}

@Singleton
internal class RoomMetadataCalendarStore @Inject constructor(
    private val database: BingeeDatabase,
    private val detailsDao: DetailsDao,
    private val seriesDao: SeriesDao,
    private val releaseEventDao: ReleaseEventDao,
    private val projector: ReleaseEventProjector,
    private val dateSource: CalendarDateSource = DefaultLocalDateSource,
    private val restoreGeneration: RestoreGeneration = RestoreGeneration()
) : MetadataCalendarStore {
    override suspend fun storeDetails(
        reference: ExternalMediaRef,
        details: MediaDetails,
        seasons: List<Season>,
        fetchedAt: Instant,
        language: String?
    ) = storeDetails(reference, details, seasons, fetchedAt, language, expectedGeneration = null)

    override suspend fun storeDetails(
        reference: ExternalMediaRef,
        details: MediaDetails,
        seasons: List<Season>,
        fetchedAt: Instant,
        language: String?,
        expectedGeneration: RestoreIdentity?
    ) {
        val write = details.toCacheWrite(fetchedAt, language)
        database.withTransaction {
            if (expectedGeneration != null) {
                restoreGeneration.ensureSameGeneration(expectedGeneration)
            } else {
                restoreGeneration.ensureNoActiveRestore()
            }
            detailsDao.storeDetails(
                candidate = write.media,
                source = reference.source,
                externalId = reference.externalId,
                details = write.details,
                genres = write.genres
            )
            if (details.mediaType == MediaType.MOVIE) {
                releaseEventDao.reconcileMovie(reference, projector.movie(details, fetchedAt))
            } else {
                seriesDao.upsertSeasonSummaries(
                    source = reference.source,
                    seriesExternalId = reference.externalId,
                    summaries = seasons.map { it.toEntity(fetchedAt) }
                )
                seasons.forEach { season ->
                    season.externalRef?.let { seasonRef ->
                        releaseEventDao.reconcileSeason(seasonRef, projector.season(season, fetchedAt))
                    }
                }
                database.watchProgressDao().reconcileSeriesCompletion(
                    reference.source,
                    reference.externalId,
                    dateSource.currentDate(),
                    fetchedAt
                )
            }
        }
    }

    override suspend fun storeSeason(seriesRef: ExternalMediaRef, payload: TmdbSeasonPayload, fetchedAt: Instant) =
        storeSeason(seriesRef, payload, fetchedAt, expectedGeneration = null)

    override suspend fun storeSeason(
        seriesRef: ExternalMediaRef,
        payload: TmdbSeasonPayload,
        fetchedAt: Instant,
        expectedGeneration: RestoreIdentity?
    ) {
        database.withTransaction {
            if (expectedGeneration != null) {
                restoreGeneration.ensureSameGeneration(expectedGeneration)
            } else {
                restoreGeneration.ensureNoActiveRestore()
            }
            val stored = seriesDao.storeSeasonEpisodes(
                source = seriesRef.source,
                seriesExternalId = seriesRef.externalId,
                season = payload.season.toEntity(fetchedAt),
                episodes = payload.episodes.map { it.toEntity(fetchedAt) },
                fetchedAt = fetchedAt,
                language = payload.language
            )
            releaseEventDao.reconcileSeason(
                stored.season,
                projector.season(payload.season, fetchedAt)
            )
            val persistedEpisodes = stored.episodes.associateBy { it.externalId }
            payload.episodes.forEach { episode ->
                releaseEventDao.reconcileEpisode(
                    episode = checkNotNull(persistedEpisodes[episode.externalRef.externalId]),
                    localMediaId = stored.season.localMediaId,
                    event = projector.episode(episode, fetchedAt)
                )
            }
            if (database.libraryDao().hasFetchedDetails(stored.season.localMediaId)) {
                database.watchProgressDao().reconcileSeriesCompletion(
                    seriesRef.source,
                    seriesRef.externalId,
                    dateSource.currentDate(),
                    fetchedAt
                )
            }
        }
    }

    private object DefaultLocalDateSource : CalendarDateSource {
        override fun currentDate(): LocalDate = LocalDate.now()
        override fun observeDate(): Flow<LocalDate> = flowOf(currentDate())
    }
}
