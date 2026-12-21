package com.cydoniancitizen.bingee.data.importexport

import com.cydoniancitizen.bingee.core.credential.TmdbCredentialStatus
import com.cydoniancitizen.bingee.core.model.BackgroundRefreshTarget
import com.cydoniancitizen.bingee.core.model.CalendarRefreshOutcome
import com.cydoniancitizen.bingee.core.model.CalendarRefreshSummary
import com.cydoniancitizen.bingee.core.model.ExternalMediaRef
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.core.model.NotificationCapabilityStatus
import com.cydoniancitizen.bingee.core.model.NotificationDelivery
import com.cydoniancitizen.bingee.core.model.NotificationDeliveryIdentity
import com.cydoniancitizen.bingee.core.model.ReleaseEvent
import com.cydoniancitizen.bingee.core.model.ReleaseEventType
import com.cydoniancitizen.bingee.core.model.ReleaseNotificationLeadTime
import com.cydoniancitizen.bingee.core.model.ReleaseNotificationPreferences
import com.cydoniancitizen.bingee.core.model.ReleaseSubjectIdentity
import com.cydoniancitizen.bingee.core.model.ReleaseSubjectType
import com.cydoniancitizen.bingee.core.result.AppResult
import com.cydoniancitizen.bingee.data.background.CalendarRefreshWorkerExecutor
import com.cydoniancitizen.bingee.data.background.WorkerRunDecision
import com.cydoniancitizen.bingee.data.notification.DefaultNotificationDispatchCoordinator
import com.cydoniancitizen.bingee.domain.background.BackgroundWorkScheduler
import com.cydoniancitizen.bingee.domain.calendar.CalendarDateSource
import com.cydoniancitizen.bingee.domain.notification.ReleaseNotificationCapability
import com.cydoniancitizen.bingee.domain.notification.ReleaseNotificationContent
import com.cydoniancitizen.bingee.domain.notification.ReleaseNotificationContentMapper
import com.cydoniancitizen.bingee.domain.notification.ReleaseNotifier
import com.cydoniancitizen.bingee.domain.repository.BackgroundRefreshPlanner
import com.cydoniancitizen.bingee.domain.repository.CalendarRefreshCoordinator
import com.cydoniancitizen.bingee.domain.repository.NotificationClaim
import com.cydoniancitizen.bingee.domain.repository.NotificationDeliveryRepository
import com.cydoniancitizen.bingee.domain.repository.ReleaseCalendarRepository
import com.cydoniancitizen.bingee.domain.repository.ReleaseNotificationPreferencesRepository
import com.cydoniancitizen.bingee.domain.repository.TmdbCredentialRepository
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Verifies that active background workers (calendar refresh & notification evaluation) started in a
 * previous database generation stop immediately and perform zero post-restore writes or notification
 * dispatches once a restore advances [RestoreGeneration].
 */
class RestoreConcurrencyGuardTest {
    private val now = Instant.parse("2026-08-18T12:00:00Z")
    private val today = LocalDate.of(2026, 8, 18)

    @Test
    fun activeCalendarRefreshWorkerAbortsAndDoesNotEnqueueNotificationsAfterRestoreGenerationChange() = runBlocking {
        val generation = RestoreGeneration()
        val refreshCalls = AtomicInteger(0)
        val notificationEnqueues = AtomicInteger(0)

        val executor = CalendarRefreshWorkerExecutor(
            planner = object : BackgroundRefreshPlanner {
                override suspend fun plan(limit: Int): AppResult<List<BackgroundRefreshTarget>> {
                    // Simulate restore completing while planner is in flight.
                    generation.beginRestore()
                    generation.endRestore()
                    return AppResult.Success(
                        listOf(BackgroundRefreshTarget(ExternalMediaRef(MediaSource.TMDB, "550"), MediaType.MOVIE))
                    )
                }

                override suspend fun claimSeasons(
                    mediaRef: ExternalMediaRef,
                    seasonNumbers: List<Int>,
                    prioritySeasonNumber: Int?
                ): AppResult<List<Int>> = AppResult.Success(emptyList())
            },
            credentialRepository = object : TmdbCredentialRepository {
                override val status: StateFlow<TmdbCredentialStatus> = MutableStateFlow(TmdbCredentialStatus.Valid)
                override suspend fun refreshLocalStatus() = Unit
                override suspend fun validateAndSave(input: String): AppResult<Unit> = AppResult.Success(Unit)
                override suspend fun revalidateStored(): AppResult<Unit> = AppResult.Success(Unit)
                override suspend fun remove(): AppResult<Unit> = AppResult.Success(Unit)
                override fun cancelValidation() = Unit
            },
            refreshCoordinator = object : CalendarRefreshCoordinator {
                override suspend fun refresh(): CalendarRefreshSummary {
                    refreshCalls.incrementAndGet()
                    error("Must not run")
                }

                override suspend fun refresh(targets: List<BackgroundRefreshTarget>): CalendarRefreshSummary {
                    refreshCalls.incrementAndGet()
                    return CalendarRefreshSummary(CalendarRefreshOutcome.COMPLETE_SUCCESS, 1, 1, 0, 0)
                }
            },
            scheduler = object : BackgroundWorkScheduler {
                override fun ensureCalendarRefresh() = Unit
                override fun reconcileNotificationWork(enabled: Boolean) = Unit
                override fun enqueueImmediateNotificationEvaluation() {
                    notificationEnqueues.incrementAndGet()
                }
            },
            restoreGeneration = generation
        )

        val decision = executor.execute(runAttemptCount = 0)
        assertEquals(WorkerRunDecision.SUCCESS, decision)
        assertEquals(0, refreshCalls.get())
        assertEquals(0, notificationEnqueues.get())
    }

    @Test
    fun activeNotificationDispatchWorkerAbortsBeforePostingOrWritingDeliveriesAfterRestore() = runBlocking {
        val generation = RestoreGeneration()
        val postedCount = AtomicInteger(0)
        val completedCount = AtomicInteger(0)
        val releasedCount = AtomicInteger(0)

        val dueEvent = ReleaseEvent(
            mediaRef = ExternalMediaRef(MediaSource.TMDB, "550"),
            subject = ReleaseSubjectIdentity(
                MediaSource.TMDB,
                ReleaseSubjectType.MEDIA,
                "550",
                ReleaseEventType.MOVIE_RELEASE
            ),
            mediaType = MediaType.MOVIE,
            eventDate = today,
            title = "Pre-restore Movie",
            posterUrl = null
        )

        val coordinator = DefaultNotificationDispatchCoordinator(
            preferencesRepository = object : ReleaseNotificationPreferencesRepository {
                override val preferences: Flow<ReleaseNotificationPreferences> = flowOf(
                    ReleaseNotificationPreferences(
                        enabled = true,
                        leadTime = ReleaseNotificationLeadTime.SAME_DAY,
                        movieReleases = true,
                        seasonPremieres = true,
                        episodeAirings = true
                    )
                )

                override suspend fun setEnabled(enabled: Boolean) = Unit
                override suspend fun setLeadTime(leadTime: ReleaseNotificationLeadTime) = Unit
                override suspend fun setMovieReleases(enabled: Boolean) = Unit
                override suspend fun setSeasonPremieres(enabled: Boolean) = Unit
                override suspend fun setEpisodeAirings(enabled: Boolean) = Unit
            },
            capability = object : ReleaseNotificationCapability {
                override fun ensureChannel() = Unit
                override fun status(): NotificationCapabilityStatus = NotificationCapabilityStatus.AVAILABLE
                override fun openSystemSettings() = Unit
            },
            calendarRepository = object : ReleaseCalendarRepository {
                override fun observeEvents(fromDate: LocalDate) = flowOf(AppResult.Success(emptyList<ReleaseEvent>()))
                override fun observeEvents(fromDate: LocalDate, throughDate: LocalDate) =
                    flowOf(AppResult.Success(emptyList<ReleaseEvent>()))
                override fun observeLastSuccessfulRefresh() = flowOf(AppResult.Success(null))
                override suspend fun getEvents(
                    fromDate: LocalDate,
                    throughDate: LocalDate
                ): AppResult<List<ReleaseEvent>> = AppResult.Success(listOf(dueEvent))
                override suspend fun backfill() = AppResult.Success(Unit)
                override suspend fun markRefreshSuccessful(at: Instant) = AppResult.Success(Unit)
            },
            deliveryRepository = object : NotificationDeliveryRepository {
                override suspend fun findDelivered(identities: Set<NotificationDeliveryIdentity>) =
                    AppResult.Success(emptySet<NotificationDeliveryIdentity>())

                override suspend fun claim(
                    identity: NotificationDeliveryIdentity,
                    notificationId: Int,
                    now: Instant
                ): AppResult<NotificationClaim> {
                    // Simulate restore occurring right as worker acquires claim.
                    generation.beginRestore()
                    generation.endRestore()
                    return AppResult.Success(NotificationClaim.Acquired("claim-token"))
                }

                override suspend fun complete(delivery: NotificationDelivery, token: String): AppResult<Boolean> {
                    completedCount.incrementAndGet()
                    return AppResult.Success(true)
                }

                override suspend fun release(identity: NotificationDeliveryIdentity, token: String): AppResult<Unit> {
                    releasedCount.incrementAndGet()
                    return AppResult.Success(Unit)
                }

                override suspend fun prune(eventDateBefore: LocalDate) = AppResult.Success(0)
            },
            contentMapper = object : ReleaseNotificationContentMapper {
                override fun map(event: ReleaseEvent, daysUntilEvent: Int) = ReleaseNotificationContent("Title", "Body")
            },
            notifier = object : ReleaseNotifier {
                override fun post(
                    event: ReleaseEvent,
                    notificationId: Int,
                    content: ReleaseNotificationContent
                ): AppResult<Unit> {
                    postedCount.incrementAndGet()
                    return AppResult.Success(Unit)
                }
            },
            clock = Clock.fixed(now, ZoneOffset.UTC),
            dateSource = object : CalendarDateSource {
                override fun currentDate(): LocalDate = today
                override fun observeDate(): Flow<LocalDate> = flowOf(today)
            },
            restoreGeneration = generation
        )

        val summary = coordinator.dispatch()
        assertEquals(0, summary.posted)
        assertEquals(0, postedCount.get())
        assertEquals(0, completedCount.get())
        assertEquals(1, releasedCount.get())
    }
}
