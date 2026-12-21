package com.cydoniancitizen.bingee.data.details

import com.cydoniancitizen.bingee.core.model.CacheFreshness
import com.cydoniancitizen.bingee.core.model.CachedMediaDetails
import com.cydoniancitizen.bingee.core.model.ExternalMediaRef
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.core.result.AppError
import com.cydoniancitizen.bingee.core.result.AppResult
import com.cydoniancitizen.bingee.data.CacheFreshnessPolicy
import com.cydoniancitizen.bingee.data.InFlightCoalescer
import com.cydoniancitizen.bingee.data.calendar.MetadataCalendarStore
import com.cydoniancitizen.bingee.data.importexport.RestoreGeneration
import com.cydoniancitizen.bingee.data.importexport.StaleRestoreGenerationException
import com.cydoniancitizen.bingee.data.library.local.DetailsDao
import com.cydoniancitizen.bingee.data.settings.AppearancePreferences
import com.cydoniancitizen.bingee.data.settings.toTmdbLanguageTag
import com.cydoniancitizen.bingee.data.tmdb.details.TmdbDetailsRemoteDataSource
import com.cydoniancitizen.bingee.data.toPersistenceError
import com.cydoniancitizen.bingee.domain.repository.MediaDetailsRepository
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

@Singleton
internal class DefaultMediaDetailsRepository @Inject constructor(
    private val detailsDao: DetailsDao,
    private val metadataStore: MetadataCalendarStore,
    private val client: TmdbDetailsRemoteDataSource,
    private val freshnessPolicy: CacheFreshnessPolicy,
    private val clock: Clock,
    private val appearancePreferences: AppearancePreferences,
    private val restoreGeneration: RestoreGeneration = RestoreGeneration()
) : MediaDetailsRepository {
    // Keyed by type too: TMDB reuses one ID for a movie and an unrelated series.
    private val inFlight = InFlightCoalescer<DetailsRefreshKey, AppResult<Unit>>()

    override fun observeDetails(tmdbId: Long, mediaType: MediaType): Flow<AppResult<CachedMediaDetails?>> {
        val reference = tmdbReferenceOrNull(tmdbId)
            ?: return flowOf(AppResult.Failure(AppError.InvalidInput))
        // Freshness depends on the app language too, so a language change re-emits the cached row as stale.
        return detailsDao.observeCachedDetails(reference.source, mediaType, reference.externalId)
            .combine(appearancePreferences.observeLanguage()) { row, language ->
                row?.toDomain(reference, freshnessPolicy, language.toTmdbLanguageTag())
            }
            .map<CachedMediaDetails?, AppResult<CachedMediaDetails?>> { AppResult.Success(it) }
            .catch { throwable ->
                if (throwable is CancellationException) throw throwable
                emit(AppResult.Failure(throwable.toPersistenceError()))
            }
    }

    override suspend fun refreshDetails(tmdbId: Long, mediaType: MediaType, force: Boolean): AppResult<Unit> {
        val normalized = tmdbReferenceOrNull(tmdbId)
            ?: return AppResult.Failure(AppError.InvalidInput)
        return inFlight.run(DetailsRefreshKey(tmdbId, mediaType, force)) {
            refreshOwned(normalized, mediaType, force)
        }
    }

    private data class DetailsRefreshKey(val tmdbId: Long, val mediaType: MediaType, val force: Boolean)

    private suspend fun refreshOwned(
        reference: ExternalMediaRef,
        mediaType: MediaType,
        force: Boolean
    ): AppResult<Unit> {
        val startedGeneration = restoreGeneration.currentIdentity
        if (startedGeneration.activeRestores > 0) {
            return AppResult.Failure(AppError.LocalStorageFailure)
        }
        val cached = try {
            val language = appearancePreferences.getEffectiveTmdbLanguage()
            detailsDao.getCachedDetails(reference.source, mediaType, reference.externalId)
                ?.toDomain(reference, freshnessPolicy, language)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            return AppResult.Failure(throwable.toPersistenceError())
        }
        if (cached != null && cached.details.mediaType != mediaType) {
            return AppResult.Failure(AppError.CorruptedData)
        }
        if (!force && cached?.freshness == CacheFreshness.FRESH) return AppResult.Success(Unit)

        val remote = client.load(reference.externalId.toLong(), mediaType)
        if (remote is AppResult.Failure) return remote
        if (!restoreGeneration.isSameGeneration(startedGeneration)) {
            return AppResult.Failure(AppError.LocalStorageFailure)
        }
        val payload = (remote as AppResult.Success).value
        val details = payload.details
        if (details.externalRef != reference || details.mediaType != mediaType) {
            return AppResult.Failure(AppError.InvalidRemoteResponse)
        }
        return try {
            val fetchedAt = clock.instant()
            // The payload names the language the client actually requested, so a response to a request
            // made before a language change is stored as such and stays stale for the new language.
            metadataStore.storeDetails(
                reference,
                details,
                payload.seasons,
                fetchedAt,
                payload.language,
                expectedGeneration = startedGeneration
            )
            AppResult.Success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: StaleRestoreGenerationException) {
            AppResult.Failure(AppError.LocalStorageFailure)
        } catch (throwable: Throwable) {
            AppResult.Failure(throwable.toPersistenceError())
        }
    }
}

private fun tmdbReferenceOrNull(tmdbId: Long): ExternalMediaRef? =
    tmdbId.takeIf { it > 0 }?.let { ExternalMediaRef(MediaSource.TMDB, it.toString()) }
