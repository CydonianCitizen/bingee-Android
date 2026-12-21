package com.cydoniancitizen.bingee.data.background

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkSchedulerIntegrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scheduler = WorkManagerBackgroundWorkScheduler(context)
    private val workManager = WorkManager.getInstance(context)

    @Test
    fun repeatedPeriodicSchedulingLeavesOneActiveWorkPerStableName() {
        scheduler.ensureCalendarRefresh()
        scheduler.ensureCalendarRefresh()
        scheduler.reconcileNotificationWork(true)
        scheduler.reconcileNotificationWork(true)

        assertEquals(1, activeCount(WorkManagerBackgroundWorkScheduler.CALENDAR_REFRESH_PERIODIC))
        assertEquals(1, activeCount(WorkManagerBackgroundWorkScheduler.RELEASE_NOTIFICATION_PERIODIC))

        scheduler.reconcileNotificationWork(false)
        workManager.getWorkInfosForUniqueWork(
            WorkManagerBackgroundWorkScheduler.RELEASE_NOTIFICATION_PERIODIC
        ).get(5, TimeUnit.SECONDS)
    }

    @Test
    fun metadataBackfillAvoidsDuplicateKeepRequestsAndNeverLosesContinuationWhileActive() {
        val testUniqueName = "metadata_backfill_chain_verification"
        workManager.cancelUniqueWork(testUniqueName).result.get(5, TimeUnit.SECONDS)
        workManager.cancelUniqueWork(WorkManagerBackgroundWorkScheduler.METADATA_BACKFILL_WORK)
            .result.get(5, TimeUnit.SECONDS)

        try {
            // Repeated KEEP enqueues with delayed requests do not create uncontrolled duplicate workers.
            scheduler.enqueueMetadataBackfill(initialDelay = Duration.ofHours(1), replace = false)
            scheduler.enqueueMetadataBackfill(initialDelay = Duration.ofHours(1), replace = false)
            val infos = workManager.getWorkInfosForUniqueWork(
                WorkManagerBackgroundWorkScheduler.METADATA_BACKFILL_WORK
            ).get(5, TimeUnit.SECONDS)
            assertEquals(1, infos.count { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING })
            scheduler.cancelTransientBackgroundWork()

            // Verify APPEND_OR_REPLACE chaining while current worker is actively RUNNING does NOT drop next batch.
            ChainedGateWorker.reset()
            val firstBatch = OneTimeWorkRequestBuilder<ChainedGateWorker>().build()
            workManager.enqueueUniqueWork(testUniqueName, ExistingWorkPolicy.REPLACE, firstBatch)
                .result.get(5, TimeUnit.SECONDS)

            assertTrue(ChainedGateWorker.firstBatchStarted.await(10, TimeUnit.SECONDS))
            // Enqueue next batch using the exact APPEND_OR_REPLACE policy while Batch 1 is still active inside doWork().
            val secondBatch = OneTimeWorkRequestBuilder<ChainedGateWorker>().build()
            workManager.enqueueUniqueWork(testUniqueName, ExistingWorkPolicy.APPEND_OR_REPLACE, secondBatch)
                .result.get(5, TimeUnit.SECONDS)

            val whileActive = workManager.getWorkInfosForUniqueWork(testUniqueName).get(5, TimeUnit.SECONDS)
            assertTrue(whileActive.any { it.id == secondBatch.id && it.state == WorkInfo.State.BLOCKED })

            // Release Batch 1 -> Batch 2 must immediately unblock and execute to completion.
            ChainedGateWorker.releaseFirstBatch.countDown()
            assertTrue(ChainedGateWorker.secondBatchCompleted.await(10, TimeUnit.SECONDS))
            assertEquals(2, ChainedGateWorker.completedRuns.get())
        } finally {
            ChainedGateWorker.releaseFirstBatch.countDown()
            workManager.cancelUniqueWork(testUniqueName).result.get(5, TimeUnit.SECONDS)
            scheduler.cancelTransientBackgroundWork()
        }
    }

    private fun activeCount(name: String): Int = workManager.getWorkInfosForUniqueWork(name).get(5, TimeUnit.SECONDS)
        .count { it.state != WorkInfo.State.CANCELLED }

    class ChainedGateWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
        override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
            val runNumber = startedRuns.incrementAndGet()
            if (runNumber == 1) {
                firstBatchStarted.countDown()
                check(releaseFirstBatch.await(10, TimeUnit.SECONDS))
                completedRuns.incrementAndGet()
            } else if (runNumber == 2) {
                completedRuns.incrementAndGet()
                secondBatchCompleted.countDown()
            }
            Result.success()
        }

        companion object {
            val startedRuns = AtomicInteger(0)
            val completedRuns = AtomicInteger(0)

            @Volatile var firstBatchStarted = CountDownLatch(1)

            @Volatile var releaseFirstBatch = CountDownLatch(1)

            @Volatile var secondBatchCompleted = CountDownLatch(1)

            fun reset() {
                startedRuns.set(0)
                completedRuns.set(0)
                firstBatchStarted = CountDownLatch(1)
                releaseFirstBatch = CountDownLatch(1)
                secondBatchCompleted = CountDownLatch(1)
            }
        }
    }
}
