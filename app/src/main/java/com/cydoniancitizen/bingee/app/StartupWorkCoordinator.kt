package com.cydoniancitizen.bingee.app

import com.cydoniancitizen.bingee.core.credential.TmdbCredentialStatus
import com.cydoniancitizen.bingee.core.model.NotificationCapabilityStatus
import com.cydoniancitizen.bingee.data.background.canAttemptBackfill
import com.cydoniancitizen.bingee.data.library.local.LibraryDao
import com.cydoniancitizen.bingee.domain.background.BackgroundWorkScheduler
import com.cydoniancitizen.bingee.domain.notification.ReleaseNotificationCapability
import com.cydoniancitizen.bingee.domain.repository.ReleaseNotificationPreferencesRepository
import com.cydoniancitizen.bingee.domain.repository.TmdbCredentialRepository
import java.time.Clock
import java.time.Duration
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

@Singleton
internal class StartupWorkCoordinator @Inject constructor(
    private val scheduler: BackgroundWorkScheduler,
    private val preferencesRepository: ReleaseNotificationPreferencesRepository,
    private val notificationCapability: ReleaseNotificationCapability,
    private val libraryDao: LibraryDao,
    private val credentialRepository: TmdbCredentialRepository,
    private val clock: Clock
) {
    suspend fun reconcile() {
        try {
            scheduler.ensureCalendarRefresh()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }
        val enabled = try {
            preferencesRepository.preferences.first().enabled
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        try {
            if (enabled) notificationCapability.ensureChannel()
            scheduler.reconcileNotificationWork(
                enabled && notificationCapability.status() == NotificationCapabilityStatus.AVAILABLE
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // WorkManager reconciles again on the next ordinary app startup.
        }
        reconcileMetadataBackfill()
    }

    private suspend fun reconcileMetadataBackfill() {
        try {
            if (credentialRepository.status.value == TmdbCredentialStatus.Checking) {
                credentialRepository.refreshLocalStatus()
            }
            if (!credentialRepository.status.value.canAttemptBackfill()) return
            val now = clock.instant()
            if (libraryDao.hasPendingMetadataBackfill(now)) {
                scheduler.enqueueMetadataBackfill(initialDelay = Duration.ZERO, replace = false)
                return
            }
            val nextRetryAt = libraryDao.nextMetadataBackfillRetryAt(now) ?: return
            val delay = Duration.between(now, nextRetryAt)
            if (!delay.isNegative && !delay.isZero) {
                scheduler.enqueueMetadataBackfill(
                    initialDelay = delay.coerceAtLeast(Duration.ofSeconds(1)),
                    replace = false
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Best-effort startup recovery; WorkManager retries on next launch.
        }
    }
}
