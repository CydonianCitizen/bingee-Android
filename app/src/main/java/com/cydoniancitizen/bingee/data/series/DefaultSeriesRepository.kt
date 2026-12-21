package com.cydoniancitizen.bingee.data.series

import com.cydoniancitizen.bingee.core.model.CacheFreshness
import com.cydoniancitizen.bingee.core.model.CachedSeason
import com.cydoniancitizen.bingee.core.model.ExternalMediaRef
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.result.AppError
import com.cydoniancitizen.bingee.core.result.AppResult
import com.cydoniancitizen.bingee.data.CacheFreshnessPolicy
import com.cydoniancitizen.bingee.data.InFlightCoalescer
import com.cydoniancitizen.bingee.data.calendar.MetadataCalendarStore
import com.cydoniancitizen.bingee.data.catchPersistence
import com.cydoniancitizen.bingee.data.importexport.RestoreGeneration
import com.cydoniancitizen.bingee.data.importexport.StaleRestoreGenerationException
import com.cydoniancitizen.bingee.data.library.local.SeriesDao
import com.cydoniancitizen.bingee.data.settings.AppearancePreferences
import com.cydoniancitizen.bingee.data.settings.toTmdbLanguageTag
import com.cydoniancitizen.bingee.data.tmdb.series.TmdbSeasonRemoteDataSource
import com.cydoniancitizen.bingee.data.toPersistenceError
import com.cydoniancitizen.bingee.domain.calendar.CalendarDateSource
import com.cydoniancitizen.bingee.domain.repository.SeriesRepository
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf

@Singleton
internal class DefaultSeriesRepository @Inject constructor(
    private val seriesDao: SeriesDao,
    private val metadataStore: MetadataCalendarStore,
    private val remote: TmdbSeasonRemoteDataSource,
    private val freshnessPolicy: CacheFreshnessPolicy,
    private val clock: Clock,
    private val dateSource: CalendarDateSource,
    private val appearancePreferences: AppearancePreferences,
    private val restoreGeneration: RestoreGeneration = RestoreGeneration()
) : SeriesRepository {
    private val inFlight = InFlightCoalescer<SeasonRefreshKey, AppResult<Unit>>()

    override fun observeSeasons(tmdbId: Long): Flow<AppResult<List<CachedSeason>>> {
        val seriesRef = tmdbReferenceOrNull(tmdbId) ?: return flowOf(AppResult.Failure(AppError.InvalidInput))
        return combine(
            seriesDao.observeSeriesSeasons(seriesRef.source, seriesRef.externalId),
            dateSource.observeDate(),
            appearancePreferences.observeLanguage()
        ) { rows, today, language ->
            AppResult.Success(
                rows.map { it.toDomain(seriesRef, today, freshnessPolicy, language.toTmdbLanguageTag()) }
            )
        }
            .catchPersistence()
    }

    override suspend fun refreshSeason(tmdbId: Long, seasonNumber: Int, force: Boolean): AppResult<Unit> {
        val seriesRef = tmdbReferenceOrNull(tmdbId) ?: return AppResult.Failure(AppError.InvalidInput)
        if (seasonNumber < 0) return AppResult.Failure(AppError.InvalidInput)
        return inFlight.run(SeasonRefreshKey(tmdbId, seasonNumber, force)) {
            refreshOwned(seriesRef, tmdbId, seasonNumber, force)
        }
    }

    private suspend fun refreshOwned(
        seriesRef: ExternalMediaRef,
        tmdbId: Long,
        seasonNumber: Int,
        force: Boolean
    ): AppResult<Unit> {
        val startedGeneration = restoreGeneration.currentIdentity
        if (startedGeneration.activeRestores > 0) {
            return AppResult.Failure(AppError.LocalStorageFailure)
        }
        val freshness = try {
            val language = appearancePreferences.getEffectiveTmdbLanguage()
            seriesDao.getSeasonForSeries(seriesRef.source, seriesRef.externalId, seasonNumber)
                ?.let { cached ->
                    cached.episodesFetchedAt?.let { freshnessPolicy.classify(it, cached.episodesLanguage, language) }
                }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            return AppResult.Failure(throwable.toPersistenceError())
        }
        if (!force && freshness == CacheFreshness.FRESH) return AppResult.Success(Unit)
        val remoteResult = remote.load(tmdbId, seasonNumber)
        if (remoteResult is AppResult.Failure) return remoteResult
        if (!restoreGeneration.isSameGeneration(startedGeneration)) {
            return AppResult.Failure(AppError.LocalStorageFailure)
        }
        val payload = (remoteResult as AppResult.Success).value
        if (payload.season.seriesRef != seriesRef || payload.season.seasonNumber != seasonNumber ||
            payload.episodes.size < payload.season.episodeCount
        ) {
            return AppResult.Failure(AppError.InvalidRemoteResponse)
        }
        return try {
            val fetchedAt = clock.instant()
            metadataStore.storeSeason(seriesRef, payload, fetchedAt, expectedGeneration = startedGeneration)
            AppResult.Success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: StaleRestoreGenerationException) {
            AppResult.Failure(AppError.LocalStorageFailure)
        } catch (throwable: Throwable) {
            AppResult.Failure(throwable.toPersistenceError())
        }
    }

    private data class SeasonRefreshKey(val tmdbId: Long, val seasonNumber: Int, val force: Boolean)
}

private fun tmdbReferenceOrNull(tmdbId: Long): ExternalMediaRef? =
    tmdbId.takeIf { it > 0 }?.let { ExternalMediaRef(MediaSource.TMDB, it.toString()) }
