package com.cydoniancitizen.bingee.data.background

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.cydoniancitizen.bingee.core.credential.TmdbCredentialStatus
import com.cydoniancitizen.bingee.core.model.CachedSeason
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.core.result.AppError
import com.cydoniancitizen.bingee.core.result.AppResult
import com.cydoniancitizen.bingee.data.importexport.RestoreGeneration
import com.cydoniancitizen.bingee.data.importexport.RestoreIdentity
import com.cydoniancitizen.bingee.data.importexport.StaleRestoreGenerationException
import com.cydoniancitizen.bingee.data.library.local.BingeeDatabase
import com.cydoniancitizen.bingee.data.library.local.DatabaseCompatibilityCheck
import com.cydoniancitizen.bingee.data.library.local.LibraryDao
import com.cydoniancitizen.bingee.data.library.local.MetadataBackfillCandidateRow
import com.cydoniancitizen.bingee.data.library.local.MetadataBackfillErrorCodes
import com.cydoniancitizen.bingee.data.tmdb.TmdbRateLimitTracker
import com.cydoniancitizen.bingee.domain.background.BackgroundWorkScheduler
import com.cydoniancitizen.bingee.domain.repository.MediaDetailsRepository
import com.cydoniancitizen.bingee.domain.repository.SeriesRepository
import com.cydoniancitizen.bingee.domain.repository.TmdbCredentialRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.yield

@HiltWorker
internal class MetadataBackfillWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParameters: WorkerParameters,
    private val executor: MetadataBackfillWorkerExecutor
) : CoroutineWorker(appContext, workerParameters) {
    override suspend fun doWork(): Result {
        if (!DatabaseCompatibilityCheck.check(applicationContext).isCompatible) {
            return Result.success()
        }
        return executor.execute(runAttemptCount) { isStopped }.toResult()
    }

    internal companion object {
        const val BATCH_SIZE = 20
        const val MAX_BATCHES_PER_RUN = 3
        const val REMOTE_CONCURRENCY_LIMIT = 2
        const val SEASONS_PER_SERIES_PASS = 4
        const val MAX_TRANSIENT_ATTEMPTS = 3

        val NOT_FOUND_COOLDOWN: Duration = Duration.ofDays(30)
        val IDENTITY_CONFLICT_COOLDOWN: Duration = Duration.ofDays(30)
        val INVALID_RESPONSE_COOLDOWN: Duration = Duration.ofHours(6)
        val SERVER_ERROR_COOLDOWN: Duration = Duration.ofHours(1)
        val NETWORK_EXHAUSTED_DELAY: Duration = Duration.ofMinutes(15)
        val MAX_SCHEDULED_RETRY_HORIZON: Duration = Duration.ofHours(24)
    }
}

internal class MetadataBackfillWorkerExecutor @Inject constructor(
    private val database: BingeeDatabase,
    private val libraryDao: LibraryDao,
    private val detailsRepository: MediaDetailsRepository,
    private val seriesRepository: SeriesRepository,
    private val credentialRepository: TmdbCredentialRepository,
    private val scheduler: BackgroundWorkScheduler,
    private val rateLimitTracker: TmdbRateLimitTracker,
    private val clock: Clock,
    private val restoreGeneration: RestoreGeneration = RestoreGeneration()
) {
    suspend fun execute(
        runAttemptCount: Int,
        maxBatchesPerRun: Int = MetadataBackfillWorker.MAX_BATCHES_PER_RUN,
        batchSize: Int = MetadataBackfillWorker.BATCH_SIZE,
        isStopped: () -> Boolean = { false }
    ): WorkerRunDecision {
        val startedGeneration = restoreGeneration.currentIdentity
        if (startedGeneration.activeRestores > 0) return WorkerRunDecision.SUCCESS

        val initialNow = clock.instant()
        val activeRateLimitDelay = rateLimitTracker.remainingDelay(initialNow)
        if (activeRateLimitDelay != null && !activeRateLimitDelay.isZero) {
            if (restoreGeneration.isSameGeneration(startedGeneration)) {
                scheduler.appendNextMetadataBackfill(
                    activeRateLimitDelay.coerceAtMost(MetadataBackfillWorker.MAX_SCHEDULED_RETRY_HORIZON)
                )
            }
            return WorkerRunDecision.SUCCESS
        }

        if (credentialRepository.status.value == TmdbCredentialStatus.Checking) {
            try {
                credentialRepository.refreshLocalStatus()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
        }
        if (!restoreGeneration.isSameGeneration(startedGeneration)) return WorkerRunDecision.SUCCESS
        if (!credentialRepository.status.value.canAttemptBackfill()) {
            // Suspend cleanly without retrying; credential configuration triggers backfill resumption.
            return WorkerRunDecision.SUCCESS
        }

        for (batchIndex in 0 until maxBatchesPerRun.coerceAtLeast(1)) {
            if (isStopped() || !restoreGeneration.isSameGeneration(startedGeneration)) {
                return WorkerRunDecision.SUCCESS
            }

            val claimTime = clock.instant()
            val candidates = try {
                database.withTransaction {
                    restoreGeneration.ensureSameGeneration(startedGeneration)
                    libraryDao.claimMetadataBackfillCandidates(batchSize, claimTime)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: StaleRestoreGenerationException) {
                return WorkerRunDecision.SUCCESS
            } catch (_: Exception) {
                return if (runAttemptCount + 1 < MetadataBackfillWorker.MAX_TRANSIENT_ATTEMPTS) {
                    WorkerRunDecision.RETRY
                } else {
                    WorkerRunDecision.SUCCESS
                }
            }

            if (!restoreGeneration.isSameGeneration(startedGeneration)) return WorkerRunDecision.SUCCESS
            if (candidates.isEmpty()) {
                schedulePendingDelayedRetryIfAny(clock.instant(), startedGeneration)
                return WorkerRunDecision.SUCCESS
            }

            val haltBatch = AtomicBoolean(false)
            val sawUnauthorized = AtomicBoolean(false)
            val rateLimitedUntil = AtomicReference<Instant?>(null)
            val results = arrayOfNulls<CandidateOutcome>(candidates.size)

            supervisorScope {
                val next = AtomicInteger(0)
                List(minOf(candidates.size, MetadataBackfillWorker.REMOTE_CONCURRENCY_LIMIT)) {
                    async {
                        while (true) {
                            val index = next.getAndIncrement()
                            if (index >= candidates.size) break
                            if (haltBatch.get() || isStopped() ||
                                !restoreGeneration.isSameGeneration(startedGeneration)
                            ) {
                                results[index] = CandidateOutcome.Skipped
                                continue
                            }
                            if (index % 16 == 0) yield()
                            val outcome = try {
                                hydrateCandidate(candidates[index], haltBatch, startedGeneration)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: StaleRestoreGenerationException) {
                                CandidateOutcome.Skipped
                            } catch (_: Throwable) {
                                CandidateOutcome.Failed(AppError.Unknown)
                            }
                            results[index] = outcome
                            if (outcome is CandidateOutcome.Failed) {
                                when (outcome.error) {
                                    AppError.Unauthorized -> {
                                        sawUnauthorized.set(true)
                                        haltBatch.set(true)
                                    }
                                    AppError.RateLimited -> {
                                        val now = clock.instant()
                                        val deadline = rateLimitTracker.currentDeadline(now)
                                            ?: now.plus(TmdbRateLimitTracker.DEFAULT_RETRY_AFTER)
                                        rateLimitedUntil.updateAndGet { prev ->
                                            if (prev != null && prev.isAfter(deadline)) prev else deadline
                                        }
                                        haltBatch.set(true)
                                    }
                                    else -> Unit
                                }
                            }
                        }
                    }
                }.awaitAll()
            }

            if (!restoreGeneration.isSameGeneration(startedGeneration)) return WorkerRunDecision.SUCCESS

            val batchSucceededCount = results.count { it is CandidateOutcome.Progressed }
            val batchAllTransientFailure = batchSucceededCount == 0 &&
                !sawUnauthorized.get() &&
                rateLimitedUntil.get() == null &&
                results.any { it is CandidateOutcome.Failed && it.error.isTransientBackfillError() }

            if (!persistBatchOutcomes(
                    candidates = candidates,
                    results = results,
                    rateLimitedUntil = rateLimitedUntil.get(),
                    applyServerCooldown = !batchAllTransientFailure ||
                        runAttemptCount + 1 >= MetadataBackfillWorker.MAX_TRANSIENT_ATTEMPTS,
                    startedGeneration = startedGeneration
                )
            ) {
                return WorkerRunDecision.SUCCESS
            }

            if (sawUnauthorized.get()) {
                try {
                    credentialRepository.revalidateStored()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
                return WorkerRunDecision.SUCCESS
            }

            val rateDeadline = rateLimitedUntil.get()
            if (rateDeadline != null) {
                val delay = Duration.between(clock.instant(), rateDeadline).coerceAtLeast(Duration.ofSeconds(1))
                if (restoreGeneration.isSameGeneration(startedGeneration)) {
                    scheduler.appendNextMetadataBackfill(
                        delay.coerceAtMost(MetadataBackfillWorker.MAX_SCHEDULED_RETRY_HORIZON)
                    )
                }
                return WorkerRunDecision.SUCCESS
            }

            if (batchAllTransientFailure) {
                return if (runAttemptCount + 1 < MetadataBackfillWorker.MAX_TRANSIENT_ATTEMPTS) {
                    WorkerRunDecision.RETRY
                } else {
                    if (restoreGeneration.isSameGeneration(startedGeneration)) {
                        val anyNetwork = results.any {
                            it is CandidateOutcome.Failed && it.error == AppError.NetworkUnavailable
                        }
                        if (anyNetwork) {
                            scheduler.appendNextMetadataBackfill(MetadataBackfillWorker.NETWORK_EXHAUSTED_DELAY)
                        } else {
                            schedulePendingDelayedRetryIfAny(clock.instant(), startedGeneration)
                        }
                    }
                    WorkerRunDecision.SUCCESS
                }
            }
        }

        if (!restoreGeneration.isSameGeneration(startedGeneration)) return WorkerRunDecision.SUCCESS
        val finishNow = clock.instant()
        val moreImmediate = try {
            libraryDao.hasPendingMetadataBackfill(finishNow)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (!restoreGeneration.isSameGeneration(startedGeneration)) return WorkerRunDecision.SUCCESS
        if (moreImmediate) {
            scheduler.appendNextMetadataBackfill(Duration.ZERO)
        } else {
            schedulePendingDelayedRetryIfAny(finishNow, startedGeneration)
        }
        return WorkerRunDecision.SUCCESS
    }

    private suspend fun hydrateCandidate(
        candidate: MetadataBackfillCandidateRow,
        haltBatch: AtomicBoolean,
        startedGeneration: RestoreIdentity
    ): CandidateOutcome {
        if (!restoreGeneration.isSameGeneration(startedGeneration)) return CandidateOutcome.Skipped
        val tmdbId = candidate.externalId.toLongOrNull()?.takeIf { it > 0L }
            ?: return CandidateOutcome.Failed(AppError.InvalidInput)

        if (candidate.mediaType == MediaType.MOVIE) {
            if (libraryDao.hasFetchedDetails(candidate.localMediaId)) {
                return CandidateOutcome.Progressed
            }
            return when (val result = detailsRepository.refreshDetails(tmdbId, MediaType.MOVIE, force = false)) {
                is AppResult.Success -> CandidateOutcome.Progressed
                is AppResult.Failure -> CandidateOutcome.Failed(result.error)
            }
        }

        var remoteSucceeded = 0
        if (!libraryDao.hasFetchedDetails(candidate.localMediaId)) {
            when (val detailsResult = detailsRepository.refreshDetails(tmdbId, MediaType.SERIES, force = false)) {
                is AppResult.Success -> remoteSucceeded++
                is AppResult.Failure -> return CandidateOutcome.Failed(detailsResult.error)
            }
        }
        if (haltBatch.get() || !restoreGeneration.isSameGeneration(startedGeneration)) {
            return if (remoteSucceeded > 0) CandidateOutcome.Progressed else CandidateOutcome.Skipped
        }

        val seasons = readSeasons(tmdbId)
        val missingSeasons = selectMissingBackfillSeasonNumbers(seasons)
        if (missingSeasons.isEmpty()) return CandidateOutcome.Progressed

        var firstError: AppError? = null
        for (seasonNumber in missingSeasons) {
            if (haltBatch.get() || !restoreGeneration.isSameGeneration(startedGeneration)) break
            val partial = seasons.any { it.season.seasonNumber == seasonNumber && it.episodesFetchedAt != null }
            when (val seasonResult = seriesRepository.refreshSeason(tmdbId, seasonNumber, force = partial)) {
                is AppResult.Success -> remoteSucceeded++
                is AppResult.Failure -> {
                    if (seasonResult.error == AppError.Unauthorized || seasonResult.error == AppError.RateLimited) {
                        return CandidateOutcome.Failed(seasonResult.error)
                    }
                    if (firstError == null) firstError = seasonResult.error
                }
            }
        }
        return when {
            remoteSucceeded > 0 -> CandidateOutcome.Progressed
            firstError != null -> CandidateOutcome.Failed(firstError)
            else -> CandidateOutcome.Skipped
        }
    }

    private suspend fun persistBatchOutcomes(
        candidates: List<MetadataBackfillCandidateRow>,
        results: Array<CandidateOutcome?>,
        rateLimitedUntil: Instant?,
        applyServerCooldown: Boolean,
        startedGeneration: RestoreIdentity
    ): Boolean = try {
        val now = clock.instant()
        database.withTransaction {
            restoreGeneration.ensureSameGeneration(startedGeneration)
            for (i in candidates.indices) {
                val candidate = candidates[i]
                when (val outcome = results[i]) {
                    CandidateOutcome.Progressed -> libraryDao.recordBackgroundRefreshOutcome(
                        source = candidate.source,
                        mediaType = candidate.mediaType,
                        externalId = candidate.externalId,
                        attemptedAt = now,
                        lastError = null,
                        nextRetryAt = null
                    )
                    is CandidateOutcome.Failed -> {
                        val (code, retryAt) = outcome.error.toPersistedBackfillFailure(
                            now = now,
                            rateLimitedUntil = rateLimitedUntil,
                            applyServerCooldown = applyServerCooldown
                        )
                        libraryDao.recordBackgroundRefreshOutcome(
                            source = candidate.source,
                            mediaType = candidate.mediaType,
                            externalId = candidate.externalId,
                            attemptedAt = now,
                            lastError = code,
                            nextRetryAt = retryAt
                        )
                    }
                    CandidateOutcome.Skipped, null -> Unit
                }
            }
        }
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: StaleRestoreGenerationException) {
        false
    } catch (_: Exception) {
        false
    }

    private suspend fun schedulePendingDelayedRetryIfAny(now: Instant, startedGeneration: RestoreIdentity) {
        val nextRetryAt = try {
            libraryDao.nextMetadataBackfillRetryAt(now)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return
        if (!restoreGeneration.isSameGeneration(startedGeneration)) return
        val delay = Duration.between(now, nextRetryAt)
        if (!delay.isNegative && !delay.isZero) {
            scheduler.appendNextMetadataBackfill(delay.coerceAtLeast(Duration.ofSeconds(1)))
        }
    }

    private suspend fun readSeasons(tmdbId: Long): List<CachedSeason> =
        when (val result = seriesRepository.observeSeasons(tmdbId).first()) {
            is AppResult.Success -> result.value
            is AppResult.Failure -> emptyList()
        }

    private sealed interface CandidateOutcome {
        data object Progressed : CandidateOutcome
        data object Skipped : CandidateOutcome
        data class Failed(val error: AppError) : CandidateOutcome
    }
}

/**
 * Hydrates verified TMDB seasons (`externalRef != null`) before orphaned stub seasons (`externalRef == null`),
 * and regular seasons (`seasonNumber > 0`) before specials (`seasonNumber == 0`), bounded per turn.
 */
internal fun selectMissingBackfillSeasonNumbers(
    seasons: List<CachedSeason>,
    limit: Int = MetadataBackfillWorker.SEASONS_PER_SERIES_PASS
): List<Int> = seasons
    .filter { !it.isKnownEmpty && (it.episodesFetchedAt == null || it.episodes.size < it.season.episodeCount) }
    .sortedWith(
        compareBy<CachedSeason> { it.season.externalRef == null }
            .thenBy { it.season.seasonNumber == 0 }
            .thenBy { it.season.seasonNumber }
    )
    .map { it.season.seasonNumber }
    .distinct()
    .take(limit.coerceAtLeast(1))

internal fun TmdbCredentialStatus.canAttemptBackfill(): Boolean = when (this) {
    TmdbCredentialStatus.Valid -> true
    is TmdbCredentialStatus.Validating -> hasStoredCredential
    is TmdbCredentialStatus.TemporarilyUnverifiable -> hasStoredCredential
    else -> false
}

private fun AppError.isTransientBackfillError(): Boolean = when (this) {
    AppError.NetworkUnavailable,
    AppError.RemoteServiceFailure,
    AppError.LocalStorageFailure -> true
    else -> false
}

private fun AppError.toPersistedBackfillFailure(
    now: Instant,
    rateLimitedUntil: Instant?,
    applyServerCooldown: Boolean
): Pair<String, Instant?> = when (this) {
    AppError.MissingData ->
        MetadataBackfillErrorCodes.NOT_FOUND to now.plus(MetadataBackfillWorker.NOT_FOUND_COOLDOWN)
    AppError.Unauthorized ->
        MetadataBackfillErrorCodes.UNAUTHORIZED to null
    AppError.RateLimited ->
        MetadataBackfillErrorCodes.RATE_LIMITED to
            (rateLimitedUntil ?: now.plus(TmdbRateLimitTracker.DEFAULT_RETRY_AFTER))
    AppError.NetworkUnavailable ->
        MetadataBackfillErrorCodes.NETWORK_UNAVAILABLE to null
    AppError.RemoteServiceFailure ->
        MetadataBackfillErrorCodes.REMOTE_SERVICE_FAILURE to
            if (applyServerCooldown) now.plus(MetadataBackfillWorker.SERVER_ERROR_COOLDOWN) else null
    AppError.InvalidRemoteResponse ->
        MetadataBackfillErrorCodes.INVALID_RESPONSE to now.plus(MetadataBackfillWorker.INVALID_RESPONSE_COOLDOWN)
    AppError.CorruptedData,
    AppError.InvalidInput,
    AppError.MediaTypeMismatch ->
        MetadataBackfillErrorCodes.IDENTITY_CONFLICT to now.plus(MetadataBackfillWorker.IDENTITY_CONFLICT_COOLDOWN)
    else ->
        MetadataBackfillErrorCodes.REMOTE_SERVICE_FAILURE to
            if (applyServerCooldown) now.plus(MetadataBackfillWorker.SERVER_ERROR_COOLDOWN) else null
}
