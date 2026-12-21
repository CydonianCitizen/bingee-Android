package com.cydoniancitizen.bingee.data.background

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import com.cydoniancitizen.bingee.core.model.CalendarRefreshOutcome
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.result.AppError
import com.cydoniancitizen.bingee.core.result.AppResult
import com.cydoniancitizen.bingee.data.importexport.RestoreGeneration
import com.cydoniancitizen.bingee.data.library.local.DatabaseCompatibilityCheck
import com.cydoniancitizen.bingee.domain.background.BackgroundWorkScheduler
import com.cydoniancitizen.bingee.domain.repository.BackgroundRefreshPlanner
import com.cydoniancitizen.bingee.domain.repository.CalendarRefreshCoordinator
import com.cydoniancitizen.bingee.domain.repository.TmdbCredentialRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import javax.inject.Inject
import kotlinx.coroutines.CancellationException

@HiltWorker
internal class CalendarRefreshWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParameters: WorkerParameters,
    private val executor: CalendarRefreshWorkerExecutor
) : CoroutineWorker(appContext, workerParameters) {
    override suspend fun doWork(): Result {
        if (!DatabaseCompatibilityCheck.check(applicationContext).isCompatible) {
            return Result.success()
        }
        return executor.execute(runAttemptCount).toResult()
    }

    internal companion object {
        const val BATCH_SIZE = BackgroundRefreshPlanner.TITLE_LIMIT
        const val MAX_ATTEMPTS = 3
    }
}

internal class CalendarRefreshWorkerExecutor @Inject constructor(
    private val planner: BackgroundRefreshPlanner,
    private val credentialRepository: TmdbCredentialRepository,
    private val refreshCoordinator: CalendarRefreshCoordinator,
    private val scheduler: BackgroundWorkScheduler,
    private val restoreGeneration: RestoreGeneration = RestoreGeneration()
) {
    suspend fun execute(runAttemptCount: Int): WorkerRunDecision {
        val startedGeneration = restoreGeneration.currentIdentity
        if (startedGeneration.activeRestores > 0) return WorkerRunDecision.SUCCESS
        val plan = when (val result = planner.plan(BATCH_SIZE)) {
            is AppResult.Success -> result.value
            is AppResult.Failure -> return workerRunDecision(result.error, runAttemptCount)
        }
        if (plan.isEmpty() || !restoreGeneration.isSameGeneration(startedGeneration)) {
            return WorkerRunDecision.SUCCESS
        }

        if (plan.any { it.mediaRef.source == MediaSource.TMDB }) {
            try {
                credentialRepository.refreshLocalStatus()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
        }
        if (!restoreGeneration.isSameGeneration(startedGeneration)) return WorkerRunDecision.SUCCESS

        val summary = refreshCoordinator.refresh(plan)
        if (!restoreGeneration.isSameGeneration(startedGeneration)) return WorkerRunDecision.SUCCESS
        return when (summary.outcome) {
            CalendarRefreshOutcome.COMPLETE_SUCCESS,
            CalendarRefreshOutcome.PARTIAL_SUCCESS -> {
                scheduler.enqueueImmediateNotificationEvaluation()
                WorkerRunDecision.SUCCESS
            }
            CalendarRefreshOutcome.NO_WORK,
            CalendarRefreshOutcome.CREDENTIAL_REQUIRED -> WorkerRunDecision.SUCCESS
            CalendarRefreshOutcome.COMPLETE_FAILURE ->
                workerRunDecision(summary.representativeError ?: AppError.Unknown, runAttemptCount)
        }
    }

    internal companion object {
        const val BATCH_SIZE = CalendarRefreshWorker.BATCH_SIZE
    }
}

internal enum class WorkerRunDecision { SUCCESS, RETRY, FAILURE }

internal fun workerRunDecision(error: AppError, runAttemptCount: Int): WorkerRunDecision = when {
    error == AppError.InvalidInput || error == AppError.UnsupportedData -> WorkerRunDecision.FAILURE
    error.isTransientWorkerError() && runAttemptCount + 1 < CalendarRefreshWorker.MAX_ATTEMPTS ->
        WorkerRunDecision.RETRY
    else -> WorkerRunDecision.SUCCESS
}

internal fun WorkerRunDecision.toResult(): ListenableWorker.Result = when (this) {
    WorkerRunDecision.SUCCESS -> ListenableWorker.Result.success()
    WorkerRunDecision.RETRY -> ListenableWorker.Result.retry()
    WorkerRunDecision.FAILURE -> ListenableWorker.Result.failure()
}

private fun AppError.isTransientWorkerError(): Boolean = when (this) {
    AppError.NetworkUnavailable,
    AppError.RateLimited,
    AppError.RemoteServiceFailure,
    AppError.LocalStorageFailure -> true
    else -> false
}
