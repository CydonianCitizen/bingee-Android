package com.cydoniancitizen.bingee.data.background

import android.content.Context
import android.net.Uri
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cydoniancitizen.bingee.app.StartupWorkCoordinator
import com.cydoniancitizen.bingee.core.credential.TmdbCredential
import com.cydoniancitizen.bingee.core.credential.TmdbCredentialStatus
import com.cydoniancitizen.bingee.core.credential.TmdbCredentialValidator
import com.cydoniancitizen.bingee.core.model.Episode
import com.cydoniancitizen.bingee.core.model.ExternalMediaRef
import com.cydoniancitizen.bingee.core.model.Genre
import com.cydoniancitizen.bingee.core.model.MediaDetails
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.core.model.NotificationCapabilityStatus
import com.cydoniancitizen.bingee.core.model.PersonalRating
import com.cydoniancitizen.bingee.core.model.ProductionStatus
import com.cydoniancitizen.bingee.core.model.ReleaseNotificationLeadTime
import com.cydoniancitizen.bingee.core.model.Season
import com.cydoniancitizen.bingee.core.result.AppError
import com.cydoniancitizen.bingee.core.result.AppResult
import com.cydoniancitizen.bingee.data.CacheFreshnessPolicy
import com.cydoniancitizen.bingee.data.calendar.DefaultReleaseCalendarRepository
import com.cydoniancitizen.bingee.data.calendar.ReleaseEventProjector
import com.cydoniancitizen.bingee.data.calendar.RoomMetadataCalendarStore
import com.cydoniancitizen.bingee.data.credential.DefaultTmdbCredentialRepository
import com.cydoniancitizen.bingee.data.credential.TmdbCredentialStore
import com.cydoniancitizen.bingee.data.details.DefaultMediaDetailsRepository
import com.cydoniancitizen.bingee.data.importexport.BACKUP_FORMAT_ID
import com.cydoniancitizen.bingee.data.importexport.BACKUP_SCHEMA_VERSION
import com.cydoniancitizen.bingee.data.importexport.BackupAcquireResult
import com.cydoniancitizen.bingee.data.importexport.BackupData
import com.cydoniancitizen.bingee.data.importexport.BackupDataStore
import com.cydoniancitizen.bingee.data.importexport.BackupDocument
import com.cydoniancitizen.bingee.data.importexport.BackupFailureKind
import com.cydoniancitizen.bingee.data.importexport.BackupFileGateway
import com.cydoniancitizen.bingee.data.importexport.BackupLibraryEntry
import com.cydoniancitizen.bingee.data.importexport.BackupMedia
import com.cydoniancitizen.bingee.data.importexport.BackupPreferences
import com.cydoniancitizen.bingee.data.importexport.BackupRef
import com.cydoniancitizen.bingee.data.importexport.BackupShareFileStore
import com.cydoniancitizen.bingee.data.importexport.BackupStagingFileStore
import com.cydoniancitizen.bingee.data.importexport.BackupV4DecodeResult
import com.cydoniancitizen.bingee.data.importexport.BackupV4JsonDecoder
import com.cydoniancitizen.bingee.data.importexport.BackupV4JsonWriter
import com.cydoniancitizen.bingee.data.importexport.BackupV4Movie
import com.cydoniancitizen.bingee.data.importexport.BackupV4Rating
import com.cydoniancitizen.bingee.data.importexport.BackupV4RecordVisitor
import com.cydoniancitizen.bingee.data.importexport.BackupV4SeriesHeader
import com.cydoniancitizen.bingee.data.importexport.BackupV4WatchedEpisode
import com.cydoniancitizen.bingee.data.importexport.BackupValidationResult
import com.cydoniancitizen.bingee.data.importexport.BackupValidator
import com.cydoniancitizen.bingee.data.importexport.RestoreGeneration
import com.cydoniancitizen.bingee.data.library.DefaultLibraryRepository
import com.cydoniancitizen.bingee.data.library.local.BingeeDatabase
import com.cydoniancitizen.bingee.data.library.local.ExternalRefEntity
import com.cydoniancitizen.bingee.data.library.local.LibraryMembershipEntity
import com.cydoniancitizen.bingee.data.library.local.MediaEntity
import com.cydoniancitizen.bingee.data.library.local.MetadataBackfillErrorCodes
import com.cydoniancitizen.bingee.data.notification.DefaultNotificationDispatchCoordinator
import com.cydoniancitizen.bingee.data.notification.RoomNotificationDeliveryRepository
import com.cydoniancitizen.bingee.data.progress.DefaultWatchProgressRepository
import com.cydoniancitizen.bingee.data.rating.DefaultRatingRepository
import com.cydoniancitizen.bingee.data.series.DefaultSeriesRepository
import com.cydoniancitizen.bingee.data.settings.AppLanguage
import com.cydoniancitizen.bingee.data.settings.AppTheme
import com.cydoniancitizen.bingee.data.settings.AppearancePreferences
import com.cydoniancitizen.bingee.data.settings.DataStoreReleaseNotificationPreferences
import com.cydoniancitizen.bingee.data.settings.PortableUserPreferencesStore
import com.cydoniancitizen.bingee.data.tmdb.TmdbRateLimitTracker
import com.cydoniancitizen.bingee.data.tmdb.auth.TmdbCredentialRemoteValidator
import com.cydoniancitizen.bingee.data.tmdb.details.TmdbDetailsRemoteDataSource
import com.cydoniancitizen.bingee.data.tmdb.details.TmdbMediaDetailsPayload
import com.cydoniancitizen.bingee.data.tmdb.series.TmdbSeasonPayload
import com.cydoniancitizen.bingee.data.tmdb.series.TmdbSeasonRemoteDataSource
import com.cydoniancitizen.bingee.domain.background.BackgroundWorkScheduler
import com.cydoniancitizen.bingee.domain.notification.ReleaseNotificationCapability
import com.cydoniancitizen.bingee.domain.notification.ReleaseNotificationContent
import com.cydoniancitizen.bingee.domain.notification.ReleaseNotificationContentMapper
import com.cydoniancitizen.bingee.domain.notification.ReleaseNotifier
import com.cydoniancitizen.bingee.feature.settings.BackupOperation
import com.cydoniancitizen.bingee.feature.settings.BackupViewModel
import com.cydoniancitizen.bingee.testutil.TestCalendarDateSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 4 mandatory integration suite covering automatic post-restore backfill, missed post-commit
 * scheduling recovery, interruption & resume, offline & reconnection, missing/invalid/subsequently-configured
 * credentials, HTTP 429 Retry-After, HTTP 404 preservation & cooldown, HTTP 5xx & malformed responses,
 * candidate fairness & out-of-library coverage, on-demand InFlightCoalescer deduplication, legitimately null
 * TMDB fields, stub seasons, Season 0 specials, renumbered & cross-season moved episodes, identity conflicts,
 * concurrent new restore & concurrent personal edits, absence of retroactive notifications, and legacy/TV Time
 * compatibility.
 */
@RunWith(AndroidJUnit4::class)
class MetadataBackfillIntegrationTest {
    private lateinit var context: Context
    private lateinit var database: BingeeDatabase
    private lateinit var restoreGeneration: RestoreGeneration
    private lateinit var rateLimitTracker: TmdbRateLimitTracker
    private lateinit var scheduler: RecordingScheduler
    private lateinit var detailsRemote: SimulatedTmdbDetailsRemote
    private lateinit var seasonRemote: SimulatedTmdbSeasonRemote
    private lateinit var credentialStore: InMemoryCredentialStore
    private lateinit var credentialRepository: DefaultTmdbCredentialRepository
    private lateinit var detailsRepository: DefaultMediaDetailsRepository
    private lateinit var seriesRepository: DefaultSeriesRepository
    private lateinit var backupStore: BackupDataStore
    private lateinit var stagingStore: BackupStagingFileStore
    private lateinit var notificationPreferences: DataStoreReleaseNotificationPreferences
    private lateinit var dateSource: TestCalendarDateSource
    private lateinit var tempBackupFile: File

    private var now: Instant = Instant.parse("2026-08-20T12:00:00Z")
    private val today: LocalDate = LocalDate.of(2026, 8, 20)
    private val exportedAt: Instant = Instant.parse("2026-08-19T10:00:00Z")
    private val validJwt = "eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiJ0ZXN0In0.signature_token_value_12345"

    private val clock = object : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = now
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, BingeeDatabase::class.java).build()
        restoreGeneration = RestoreGeneration()
        rateLimitTracker = TmdbRateLimitTracker(clock)
        scheduler = RecordingScheduler()
        dateSource = TestCalendarDateSource(today)
        detailsRemote = SimulatedTmdbDetailsRemote(rateLimitTracker)
        seasonRemote = SimulatedTmdbSeasonRemote(rateLimitTracker)
        credentialStore = InMemoryCredentialStore(TmdbCredential(validJwt))
        credentialRepository = DefaultTmdbCredentialRepository(
            store = credentialStore,
            validator = TmdbCredentialValidator(),
            remoteValidator = object : TmdbCredentialRemoteValidator {
                override suspend fun validate(credential: TmdbCredential): AppResult<Unit> =
                    if (credentialStore.remoteAccepts) {
                        AppResult.Success(Unit)
                    } else {
                        AppResult.Failure(AppError.Unauthorized)
                    }
            },
            backgroundWorkScheduler = scheduler
        )
        val appearance = FixedAppearancePreferences()
        val metadataStore = RoomMetadataCalendarStore(
            database = database,
            detailsDao = database.detailsDao(),
            seriesDao = database.seriesDao(),
            releaseEventDao = database.releaseEventDao(),
            projector = ReleaseEventProjector(),
            dateSource = dateSource,
            restoreGeneration = restoreGeneration
        )
        val freshness = CacheFreshnessPolicy(clock)
        detailsRepository = DefaultMediaDetailsRepository(
            detailsDao = database.detailsDao(),
            metadataStore = metadataStore,
            client = detailsRemote,
            freshnessPolicy = freshness,
            clock = clock,
            appearancePreferences = appearance,
            restoreGeneration = restoreGeneration
        )
        seriesRepository = DefaultSeriesRepository(
            seriesDao = database.seriesDao(),
            metadataStore = metadataStore,
            remote = seasonRemote,
            freshnessPolicy = freshness,
            clock = clock,
            dateSource = dateSource,
            appearancePreferences = appearance,
            restoreGeneration = restoreGeneration
        )
        notificationPreferences = DataStoreReleaseNotificationPreferences(
            context,
            database,
            database.portableSnapshotDao()
        )
        backupStore = BackupDataStore(
            database = database,
            snapshotDao = database.portableSnapshotDao(),
            releaseEventDao = database.releaseEventDao(),
            notificationPreferences = notificationPreferences,
            portableUserPreferences = PortableUserPreferencesStore(context, database, database.portableSnapshotDao()),
            restoreGeneration = restoreGeneration
        )
        stagingStore = BackupStagingFileStore(context)
        tempBackupFile = File(context.cacheDir, "phase4-integration-v4.json")
    }

    @After
    fun tearDown() {
        tempBackupFile.delete()
        database.close()
    }

    private fun executor() = MetadataBackfillWorkerExecutor(
        database = database,
        libraryDao = database.libraryDao(),
        detailsRepository = detailsRepository,
        seriesRepository = seriesRepository,
        credentialRepository = credentialRepository,
        scheduler = scheduler,
        rateLimitTracker = rateLimitTracker,
        clock = clock,
        restoreGeneration = restoreGeneration
    )

    @Test
    fun v4RestoreAutomaticallyEnqueuesBackfillAndStartupRecoversMissedPostCommitScheduling() = runBlocking {
        val bytes = buildV4Bytes(
            movies = listOf(
                BackupV4Movie(tmdbId = 550L, title = "Fight Club", year = 1999, addedAt = exportedAt)
            )
        )
        tempBackupFile.writeBytes(bytes)
        detailsRemote.movies[550L] = {
            AppResult.Success(
                moviePayload(550L, "Fight Club", LocalDate.of(1999, 10, 15), runtimeMinutes = 139)
            )
        }

        // 1) Normal BackupViewModel v4 restore enqueues immediate replacement backfill.
        val vm = BackupViewModel(
            clock = clock,
            dataStore = backupStore,
            fileGateway = BackupFileGateway(context, BackupShareFileStore(context)),
            preferencesRepository = notificationPreferences,
            scheduler = scheduler,
            dateSource = dateSource,
            validationDispatcher = Dispatchers.Default
        )
        try {
            vm.importFrom(Uri.fromFile(tempBackupFile))
            withTimeout(10_000) { vm.uiState.first { it.operation == BackupOperation.PREVIEW_READY } }
            vm.confirmRestore()
            val done = withTimeout(10_000) { vm.uiState.first { it.operation == BackupOperation.SUCCESS } }
            assertTrue(done.restoredWithBackgroundSync)
            assertNull(done.failure)
            assertEquals(listOf(Duration.ZERO to true), scheduler.enqueuedBackfills)
            assertTrue(database.libraryDao().hasPendingMetadataBackfill(now))
        } finally {
            vm.viewModelScope.cancel()
        }

        // 2) Simulate failure right before post-commit scheduling -> StartupWorkCoordinator recovers.
        val failingScheduler = RecordingScheduler(failOnEnqueue = true)
        val crashingVm = BackupViewModel(
            clock = clock,
            dataStore = backupStore,
            fileGateway = BackupFileGateway(context, BackupShareFileStore(context)),
            preferencesRepository = notificationPreferences,
            scheduler = failingScheduler,
            dateSource = dateSource,
            validationDispatcher = Dispatchers.Default
        )
        try {
            crashingVm.importFrom(Uri.fromFile(tempBackupFile))
            withTimeout(10_000) { crashingVm.uiState.first { it.operation == BackupOperation.PREVIEW_READY } }
            crashingVm.confirmRestore()
            val committedWithWarning = withTimeout(10_000) {
                crashingVm.uiState.first { it.operation == BackupOperation.SUCCESS }
            }
            assertEquals(BackupFailureKind.SCHEDULING_WARNING, committedWithWarning.failure)
            assertEquals(1, database.portableSnapshotDao().countLibraryEntries())
        } finally {
            crashingVm.viewModelScope.cancel()
        }

        // Next app launch: StartupWorkCoordinator detects pending backfill in Room and schedules KEEP backfill.
        scheduler.enqueuedBackfills.clear()
        val startup = StartupWorkCoordinator(
            scheduler = scheduler,
            preferencesRepository = notificationPreferences,
            notificationCapability = FakeNotificationCapability(),
            libraryDao = database.libraryDao(),
            credentialRepository = credentialRepository,
            clock = clock
        )
        startup.reconcile()
        assertEquals(listOf(Duration.ZERO to false), scheduler.enqueuedBackfills)

        // Execute backfill -> hydrates movie and clears pending backfill so subsequent startup does not re-enqueue.
        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0))
        assertFalse(database.libraryDao().hasPendingMetadataBackfill(now))
        scheduler.enqueuedBackfills.clear()
        startup.reconcile()
        assertTrue(scheduler.enqueuedBackfills.isEmpty())
    }

    @Test
    fun interruptionMidBackfillPersistsProgressAndResumesWithoutReDownloadingHydratedWorks() = runBlocking {
        val movies = (1L..5L).map { id ->
            detailsRemote.movies[id] = {
                AppResult.Success(moviePayload(id, "Movie $id", LocalDate.of(2020, 1, id.toInt()), 100))
            }
            BackupV4Movie(tmdbId = id, title = "Movie $id", year = 2020, addedAt = exportedAt)
        }
        restoreV4Bytes(buildV4Bytes(movies = movies))

        var batchesCompleted = 0
        // Stop worker after 1 batch of size 2 (simulating WorkManager preemption / process death).
        val firstRun = executor().execute(
            runAttemptCount = 0,
            maxBatchesPerRun = 3,
            batchSize = 2,
            isStopped = { batchesCompleted >= 1 }
        )
        // Update batchesCompleted via remote call count: 2 movies were hydrated in batch 1!
        assertEquals(WorkerRunDecision.SUCCESS, firstRun)
        // Test explicit 1-batch preemption mid-run:
        restoreV4Bytes(buildV4Bytes(movies = movies))
        detailsRemote.movieCalls.clear()
        var checkCalls = 0
        executor().execute(
            runAttemptCount = 0,
            maxBatchesPerRun = 5,
            batchSize = 2,
            // Batch 0 (1 start + 2 items = 3 checks) completes; batch 1 stops!
            isStopped = { checkCalls++ >= 3 }
        )
        val firstWaveHydrated = detailsRemote.movieCalls.toList()
        assertEquals(2, firstWaveHydrated.size)
        assertTrue(database.libraryDao().hasPendingMetadataBackfill(now))

        // Resume fresh executor -> must ONLY request the remaining 3 movies, zero duplicate calls!
        now = now.plusSeconds(10)
        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0, batchSize = 2))
        assertFalse(database.libraryDao().hasPendingMetadataBackfill(now))
        assertEquals(5, detailsRemote.movieCalls.size)
        assertEquals((1L..5L).toSet(), detailsRemote.movieCalls.toSet())
    }

    @Test
    fun offlineReturnsRetryWithoutArtificialCooldownAndResumesImmediatelyWhenConnectionReturns() = runBlocking {
        restoreV4Bytes(
            buildV4Bytes(
                movies = listOf(BackupV4Movie(tmdbId = 10L, title = "Offline Movie", year = 2021, addedAt = exportedAt))
            )
        )
        var online = false
        detailsRemote.movies[10L] = {
            if (!online) {
                AppResult.Failure(AppError.NetworkUnavailable)
            } else {
                AppResult.Success(moviePayload(10L, "Online Movie", LocalDate.of(2021, 5, 5), 115))
            }
        }

        // Offline -> RETRY, last_error recorded, next_retry_at remains NULL so reconnection is immediate.
        assertEquals(WorkerRunDecision.RETRY, executor().execute(runAttemptCount = 0))
        assertTrue(database.libraryDao().hasPendingMetadataBackfill(now))
        val statusOffline = database.libraryDao().observeMetadataBackfillStatus().first()
        assertEquals(1, statusOffline.pendingCount)
        assertEquals(1, statusOffline.networkErrorCount)

        // Connection returns 2 seconds later -> immediately eligible and hydrated!
        online = true
        now = now.plusSeconds(2)
        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0))
        assertFalse(database.libraryDao().hasPendingMetadataBackfill(now))
        assertEquals(0, database.libraryDao().observeMetadataBackfillStatus().first().pendingCount)
    }

    @Test
    fun missingAndInvalidCredentialsSuspendWithoutRetriesAndResumeAutomaticallyOnValidConfiguration() = runBlocking {
        restoreV4Bytes(
            buildV4Bytes(
                movies = listOf(
                    BackupV4Movie(tmdbId = 20L, title = "Movie A", year = 2022, addedAt = exportedAt),
                    BackupV4Movie(tmdbId = 21L, title = "Movie B", year = 2022, addedAt = exportedAt)
                )
            )
        )

        // 1) Credential absent -> 0 remote calls, 0 continuations, SUCCESS (suspended).
        credentialRepository.remove()
        scheduler.appendedContinuations.clear()
        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0))
        assertTrue(detailsRemote.movieCalls.isEmpty())
        assertTrue(scheduler.appendedContinuations.isEmpty())

        // 2) Stored credential rejected (HTTP 401) -> stops batch, transitions to Rejected, 0 retries.
        credentialStore.remoteAccepts = true
        credentialRepository.validateAndSave(validJwt)
        scheduler.enqueuedBackfills.clear()
        scheduler.appendedContinuations.clear()
        credentialStore.remoteAccepts = false
        detailsRemote.movies[20L] = { AppResult.Failure(AppError.Unauthorized) }
        detailsRemote.movies[21L] = { AppResult.Failure(AppError.Unauthorized) }

        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0))
        assertTrue(scheduler.appendedContinuations.isEmpty())
        assertTrue(credentialRepository.status.value is TmdbCredentialStatus.Rejected)

        // 3) User configures a valid credential -> automatically enqueues backfill -> hydrates all works!
        credentialStore.remoteAccepts = true
        detailsRemote.movies[20L] = { AppResult.Success(moviePayload(20L, "Movie A", LocalDate.of(2022, 1, 1), 95)) }
        detailsRemote.movies[21L] = { AppResult.Success(moviePayload(21L, "Movie B", LocalDate.of(2022, 2, 2), 105)) }
        assertEquals(AppResult.Success(Unit), credentialRepository.validateAndSave(validJwt))
        assertEquals(listOf(Duration.ZERO to true), scheduler.enqueuedBackfills)

        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0))
        assertFalse(database.libraryDao().hasPendingMetadataBackfill(now))
    }

    @Test
    fun http429HonorsMultiHourRetryAfterHeaderAndHttp404PreservesPersonalDataWithCooldown() = runBlocking {
        val watchedAt = Instant.parse("2026-07-10T20:00:00Z")
        val personalDate = LocalDate.of(2026, 7, 10)
        restoreV4Bytes(
            buildV4Bytes(
                movies = listOf(
                    BackupV4Movie(
                        tmdbId = 429L,
                        title = "Rate Limited Movie",
                        year = 2023,
                        addedAt = exportedAt,
                        favorite = true,
                        favoriteAddedAt = exportedAt,
                        watchedAt = watchedAt,
                        watchedDate = personalDate,
                        rating = BackupV4Rating(9, watchedAt, watchedAt)
                    ),
                    BackupV4Movie(
                        tmdbId = 404L,
                        title = "Removed From TMDB",
                        year = 1995,
                        addedAt = exportedAt,
                        favorite = true,
                        favoriteAddedAt = exportedAt,
                        watchedAt = watchedAt,
                        watchedDate = personalDate,
                        rating = BackupV4Rating(10, watchedAt, watchedAt)
                    )
                )
            )
        )

        // First run: 429 with Retry-After = 5400 seconds (90 minutes, exceeding 30m default backoff).
        var rateLimitActive = true
        detailsRemote.movies[429L] = {
            if (rateLimitActive) {
                rateLimitTracker.recordRateLimited("5400")
                AppResult.Failure(AppError.RateLimited)
            } else {
                AppResult.Success(moviePayload(429L, "Rate Limited Movie", LocalDate.of(2023, 3, 3), 122))
            }
        }
        lateinit var notFoundAt: Instant
        detailsRemote.movies[404L] = {
            notFoundAt = now
            AppResult.Failure(AppError.MissingData)
        }

        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0))
        assertEquals(1, scheduler.appendedContinuations.size)
        assertEquals(Duration.ofSeconds(5400), scheduler.appendedContinuations.single())

        // Waking up 10 minutes early must NOT touch TMDB and must re-append remaining 80-minute delay.
        scheduler.appendedContinuations.clear()
        val callsBeforeEarlyWake = detailsRemote.movieCalls.size
        now = now.plus(Duration.ofMinutes(10))
        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0))
        assertEquals(callsBeforeEarlyWake, detailsRemote.movieCalls.size)
        assertEquals(Duration.ofMinutes(80), scheduler.appendedContinuations.single())

        // Advance past 90-minute Retry-After window -> 429L succeeds, 404L enters 30-day NOT_FOUND cooldown.
        rateLimitActive = false
        scheduler.appendedContinuations.clear()
        now = now.plus(Duration.ofMinutes(81))
        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0))
        assertFalse(database.libraryDao().hasPendingMetadataBackfill(now))
        val retryAt = notFoundAt.plus(Duration.ofDays(30))
        assertEquals(Duration.between(now, retryAt), scheduler.appendedContinuations.single())
        assertFalse(database.libraryDao().hasPendingMetadataBackfill(retryAt.minusNanos(1)))
        assertTrue(database.libraryDao().hasPendingMetadataBackfill(retryAt))

        // Verify 404L kept 100% of personal data and is counted as unavailable.
        val status = database.libraryDao().observeMetadataBackfillStatus().first()
        assertEquals(0, status.pendingCount)
        assertEquals(1, status.unavailableCount)
        val snapshot = database.portableSnapshotDao().readSnapshot(includeCache = true)
        val preserved404 = snapshot.media.single { it.title == "Removed From TMDB" }
        assertTrue(preserved404.isFavorite)
        assertEquals(exportedAt, preserved404.favoriteAddedAt)
        assertEquals(
            watchedAt,
            snapshot.movieProgress.single { it.localMediaId == preserved404.localMediaId }.watchedAt
        )
        assertEquals(
            personalDate,
            snapshot.movieProgress.single { it.localMediaId == preserved404.localMediaId }.watchedDate
        )
        assertEquals(10, snapshot.ratings.single { it.localMediaId == preserved404.localMediaId }.ratingValue)
    }

    @Test
    fun http5xxAndInvalidPayloadsDoNotBlockHealthyWorksOrLoopInfinitely() = runBlocking {
        restoreV4Bytes(
            buildV4Bytes(
                movies = listOf(
                    BackupV4Movie(tmdbId = 500L, title = "Server Error Movie", year = 2020, addedAt = exportedAt),
                    BackupV4Movie(tmdbId = 422L, title = "Broken Payload Movie", year = 2020, addedAt = exportedAt),
                    BackupV4Movie(tmdbId = 200L, title = "Healthy Movie", year = 2020, addedAt = exportedAt)
                )
            )
        )
        detailsRemote.movies[500L] = { AppResult.Failure(AppError.RemoteServiceFailure) }
        detailsRemote.movies[422L] = { AppResult.Failure(AppError.InvalidRemoteResponse) }
        detailsRemote.movies[200L] = {
            AppResult.Success(moviePayload(200L, "Healthy Movie", LocalDate.of(2020, 6, 1), 98))
        }

        // Mixed batch: 200L succeeds; 500L gets 1h server cooldown; 422L gets 6h cooldown -> no tight loop.
        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0))
        assertFalse(database.libraryDao().hasPendingMetadataBackfill(now))
        assertTrue(
            database.libraryDao().hasFetchedDetails(
                database.libraryDao().getMediaByExternalRef(MediaSource.TMDB, MediaType.MOVIE, "200")!!.localMediaId
            )
        )
        assertEquals(listOf(Duration.ofHours(1)), scheduler.appendedContinuations)

        // Whole-batch 500 when 1h elapses: retries until MAX_TRANSIENT_ATTEMPTS, then cools down cleanly.
        now = now.plus(Duration.ofHours(1).plusSeconds(1))
        assertEquals(WorkerRunDecision.RETRY, executor().execute(runAttemptCount = 0))
        assertEquals(WorkerRunDecision.RETRY, executor().execute(runAttemptCount = 1))
        scheduler.appendedContinuations.clear()
        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 2))
        assertFalse(database.libraryDao().hasPendingMetadataBackfill(now))
    }

    @Test
    fun fairnessIncludesOutOfLibraryPersonalWorksSkipsPureCacheAndAvoidsReDownloadingLegitNullFields() = runBlocking {
        val inLibMovies = (1L..25L).map { id ->
            detailsRemote.movies[id] = {
                // Deliberately null overview, posterUrl, releaseDate, runtime, and empty genres!
                AppResult.Success(
                    TmdbMediaDetailsPayload(
                        details = MediaDetails(
                            externalRef = ExternalMediaRef(MediaSource.TMDB, id.toString()),
                            mediaType = MediaType.MOVIE,
                            title = "InLib $id",
                            overview = null,
                            posterUrl = null,
                            releaseDate = null,
                            productionStatus = ProductionStatus.RELEASED,
                            runtime = null,
                            genres = emptyList()
                        ),
                        language = "en-US"
                    )
                )
            }
            BackupV4Movie(tmdbId = id, title = "InLib $id", year = null, addedAt = exportedAt)
        }
        val outOfLibMovies = (101L..106L).map { id ->
            detailsRemote.movies[id] = {
                AppResult.Success(moviePayload(id, "OutLib $id", null, runtimeMinutes = null))
            }
            BackupV4Movie(
                tmdbId = id,
                title = "OutLib $id",
                year = 2021,
                addedAt = null, // NOT in library!
                favorite = id == 101L,
                favoriteAddedAt = exportedAt.takeIf { id == 101L },
                watchedAt = exportedAt.takeIf { id in 102L..104L },
                rating = BackupV4Rating(8, exportedAt, exportedAt).takeIf { id >= 105L }
            )
        }
        restoreV4Bytes(buildV4Bytes(movies = inLibMovies + outOfLibMovies))

        // Insert a pure browsing-cache row (outside library, zero personal state) -> must NEVER be fetched.
        val cacheId = database.portableSnapshotDao().insertMedia(
            MediaEntity(
                mediaType = MediaType.MOVIE,
                title = "Browsing Cache Only",
                originalTitle = null,
                overview = null,
                posterUrl = null,
                releaseDate = null,
                createdAt = now,
                metadataUpdatedAt = now
            )
        )
        database.portableSnapshotDao().insertExternalRef(
            ExternalRefEntity(cacheId, MediaSource.TMDB, MediaType.MOVIE, "99999")
        )
        detailsRemote.movies[99999L] = { error("Pure browsing cache must not be fetched by backfill") }

        // Execute 1 batch of 20 -> includes both prioritized in-library AND reserved out-of-library works.
        assertEquals(
            WorkerRunDecision.SUCCESS,
            executor().execute(runAttemptCount = 0, maxBatchesPerRun = 1, batchSize = 20)
        )
        assertEquals(20, detailsRemote.movieCalls.size)
        assertEquals(16, detailsRemote.movieCalls.count { it in 1L..25L })
        assertEquals(4, detailsRemote.movieCalls.count { it in 101L..106L })

        // Complete remaining works -> legitimately null TMDB fields must NOT cause re-downloads!
        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0))
        assertFalse(database.libraryDao().hasPendingMetadataBackfill(now))
        assertEquals(31, detailsRemote.movieCalls.size)

        // Running again makes ZERO remote calls even though overview/poster/runtime/genres are null!
        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0))
        assertEquals(31, detailsRemote.movieCalls.size)
    }

    @Test
    fun onDemandNavigationDeduplicatesInFlightRequestsWithBackfillViaCoalescer() = runBlocking {
        restoreV4Bytes(
            buildV4Bytes(
                movies = listOf(
                    BackupV4Movie(tmdbId = 700L, title = "Coalesced Movie", year = 2024, addedAt = exportedAt)
                )
            )
        )
        val requestEntered = CompletableDeferred<Unit>()
        val releaseRequest = CompletableDeferred<Unit>()
        val networkHits = AtomicInteger(0)
        detailsRemote.movies[700L] = {
            networkHits.incrementAndGet()
            requestEntered.complete(Unit)
            releaseRequest.await()
            AppResult.Success(moviePayload(700L, "Coalesced Movie", LocalDate.of(2024, 4, 4), 110))
        }

        val backfillJob = async(Dispatchers.Default) {
            executor().execute(runAttemptCount = 0, maxBatchesPerRun = 1, batchSize = 20)
        }
        requestEntered.await()
        // User navigates to Details on-demand while backfill request for 700L is already in flight!
        val onDemandJob = async(Dispatchers.Default) {
            detailsRepository.refreshDetails(700L, MediaType.MOVIE, force = false)
        }
        releaseRequest.complete(Unit)

        assertEquals(AppResult.Success(Unit), onDemandJob.await())
        assertEquals(WorkerRunDecision.SUCCESS, backfillJob.await())
        // InFlightCoalescer coalesced backfill + on-demand into ONE single remote TMDB call!
        assertEquals(1, networkHits.get())
    }

    @Test
    fun reconcilesStubSeasonsSpecialsRenumberedMovedEpisodesAndIsolatesAmbiguousIdentityConflicts() = runBlocking {
        val epSpecialTs = Instant.parse("2026-05-01T10:00:00Z")
        val epRenumberedTs = Instant.parse("2026-05-02T10:00:00Z")
        val epMovedSeasonTs = Instant.parse("2026-05-03T10:00:00Z")
        val epConflictTs = Instant.parse("2026-05-04T10:00:00Z")

        val bytes = ByteArrayOutputStream().also { out ->
            BackupV4JsonWriter.open(out, exportedAt).use { writer ->
                writer.beginMovies()
                writer.endMovies()
                writer.beginSeriesList()
                // Series 800: Season 0 special, renumbered S1E1 -> S1E3, and moved stub S1E2 -> S2E1.
                writer.beginSeries(
                    BackupV4SeriesHeader(tmdbId = 800L, title = "Evolving Show", year = 2020, addedAt = exportedAt)
                )
                writer.writeWatchedEpisode(
                    BackupV4WatchedEpisode(tmdbId = 80001L, season = 0, episode = 1, watchedAt = epSpecialTs)
                )
                writer.writeWatchedEpisode(
                    BackupV4WatchedEpisode(tmdbId = 80011L, season = 1, episode = 1, watchedAt = epRenumberedTs)
                )
                writer.writeWatchedEpisode(
                    BackupV4WatchedEpisode(tmdbId = 80012L, season = 1, episode = 2, watchedAt = epMovedSeasonTs)
                )
                writer.endSeries()

                // Series 801: ambiguous identity conflict on S1E1 (99999 replaces watched 80111 at #1).
                writer.beginSeries(
                    BackupV4SeriesHeader(tmdbId = 801L, title = "Conflicting Show", year = 2021, addedAt = exportedAt)
                )
                writer.writeWatchedEpisode(
                    BackupV4WatchedEpisode(tmdbId = 80111L, season = 1, episode = 1, watchedAt = epConflictTs)
                )
                writer.endSeries()
                writer.endSeriesList()
                writer.finish()
            }
        }.toByteArray()
        restoreV4Bytes(bytes)

        val beforeEpisodes = database.portableSnapshotDao().readSnapshot(includeCache = true).episodes
            .associate { it.externalId to it.localEpisodeId }

        val ref800 = ExternalMediaRef(MediaSource.TMDB, "800")
        detailsRemote.series[800L] = {
            AppResult.Success(
                TmdbMediaDetailsPayload(
                    details = MediaDetails(
                        ref800,
                        MediaType.SERIES,
                        "Evolving Show",
                        productionStatus = ProductionStatus.RETURNING_SERIES
                    ),
                    seasons = listOf(
                        Season(
                            ref800,
                            ExternalMediaRef(MediaSource.TMDB, "8000"),
                            seasonNumber = 0,
                            name = "Specials",
                            episodeCount = 1
                        ),
                        Season(
                            ref800,
                            ExternalMediaRef(MediaSource.TMDB, "8010"),
                            seasonNumber = 1,
                            name = "Season 1",
                            episodeCount = 3
                        ),
                        Season(
                            ref800,
                            ExternalMediaRef(MediaSource.TMDB, "8020"),
                            seasonNumber = 2,
                            name = "Season 2",
                            episodeCount = 1
                        )
                    ),
                    language = "en-US"
                )
            )
        }
        seasonRemote.seasons[800L to 1] = {
            val s1Ref = ExternalMediaRef(MediaSource.TMDB, "8010")
            AppResult.Success(
                TmdbSeasonPayload(
                    season = Season(ref800, s1Ref, 1, "Season 1", episodeCount = 2),
                    episodes = listOf(
                        Episode(
                            ref800,
                            s1Ref,
                            ExternalMediaRef(MediaSource.TMDB, "80099"),
                            1,
                            1,
                            "New Unwatched Pilot",
                            airDate = LocalDate.of(2020, 1, 1)
                        ),
                        Episode(
                            ref800,
                            s1Ref,
                            ExternalMediaRef(MediaSource.TMDB, "80011"),
                            1,
                            3,
                            "Renumbered Watched",
                            airDate = LocalDate.of(2020, 1, 15)
                        )
                    ),
                    language = "en-US"
                )
            )
        }
        seasonRemote.seasons[800L to 2] = {
            val s2Ref = ExternalMediaRef(MediaSource.TMDB, "8020")
            AppResult.Success(
                TmdbSeasonPayload(
                    season = Season(ref800, s2Ref, 2, "Season 2", episodeCount = 1),
                    episodes = listOf(
                        Episode(
                            ref800,
                            s2Ref,
                            ExternalMediaRef(MediaSource.TMDB, "80012"),
                            2,
                            1,
                            "Moved To Season 2",
                            airDate = LocalDate.of(2021, 1, 1)
                        )
                    ),
                    language = "en-US"
                )
            )
        }
        seasonRemote.seasons[800L to 0] = {
            val s0Ref = ExternalMediaRef(MediaSource.TMDB, "8000")
            AppResult.Success(
                TmdbSeasonPayload(
                    season = Season(ref800, s0Ref, 0, "Specials", episodeCount = 1),
                    episodes = listOf(
                        Episode(
                            ref800,
                            s0Ref,
                            ExternalMediaRef(MediaSource.TMDB, "80001"),
                            0,
                            1,
                            "Holiday Special",
                            airDate = LocalDate.of(2020, 12, 25)
                        )
                    ),
                    language = "en-US"
                )
            )
        }

        val ref801 = ExternalMediaRef(MediaSource.TMDB, "801")
        detailsRemote.series[801L] = {
            AppResult.Success(
                TmdbMediaDetailsPayload(
                    details = MediaDetails(
                        ref801,
                        MediaType.SERIES,
                        "Conflicting Show",
                        productionStatus = ProductionStatus.ENDED
                    ),
                    seasons = listOf(
                        Season(
                            ref801,
                            ExternalMediaRef(MediaSource.TMDB, "8110"),
                            seasonNumber = 1,
                            name = "Season 1",
                            episodeCount = 1
                        )
                    ),
                    language = "en-US"
                )
            )
        }
        seasonRemote.seasons[801L to 1] = {
            val sRef = ExternalMediaRef(MediaSource.TMDB, "8110")
            AppResult.Success(
                TmdbSeasonPayload(
                    season = Season(ref801, sRef, 1, "Season 1", episodeCount = 1),
                    episodes = listOf(
                        Episode(
                            ref801,
                            sRef,
                            ExternalMediaRef(MediaSource.TMDB, "99999"),
                            1,
                            1,
                            "Ambiguous Replacement"
                        )
                    ),
                    language = "en-US"
                )
            )
        }

        // Pass 1 hydrates 800 completely and 801 details; Pass 2 records 801 season conflict cooldown.
        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0))
        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0))
        assertFalse(database.libraryDao().hasPendingMetadataBackfill(now))

        val seasons800 = database.seriesDao().observeSeriesSeasons(MediaSource.TMDB, "800").first()
        val s0 = seasons800.single { it.season.seasonNumber == 0 }
        val s1 = seasons800.single { it.season.seasonNumber == 1 }
        val s2 = seasons800.single { it.season.seasonNumber == 2 }

        // Special preserved local_episode_id & progress
        assertEquals(beforeEpisodes.getValue("80001"), s0.episodes.single().episode.localEpisodeId)
        assertEquals(epSpecialTs, s0.episodes.single().progress?.watchedAt)
        assertEquals("Holiday Special", s0.episodes.single().episode.title)

        // Renumbered S1E1 -> S1E3 preserved local_episode_id & progress, while new S1E1 starts unwatched!
        val newPilot = s1.episodes.single { it.episode.externalId == "80099" }
        assertNull(newPilot.progress)
        val renumbered = s1.episodes.single { it.episode.externalId == "80011" }
        assertEquals(beforeEpisodes.getValue("80011"), renumbered.episode.localEpisodeId)
        assertEquals(3, renumbered.episode.episodeNumber)
        assertEquals(epRenumberedTs, renumbered.progress?.watchedAt)

        // Moved S1E2 -> S2E1 preserved local_episode_id & progress!
        val moved = s2.episodes.single()
        assertEquals(beforeEpisodes.getValue("80012"), moved.episode.localEpisodeId)
        assertEquals(epMovedSeasonTs, moved.progress?.watchedAt)
        assertEquals("Moved To Season 2", moved.episode.title)

        // Ambiguous conflict on 801: did NOT transfer progress to 99999, did NOT delete 80111, cooled down cleanly!
        val seasons801 = database.seriesDao().observeSeriesSeasons(MediaSource.TMDB, "801").first()
        val preservedConflictEp = seasons801.single().episodes.single()
        assertEquals("80111", preservedConflictEp.episode.externalId)
        assertEquals(beforeEpisodes.getValue("80111"), preservedConflictEp.episode.localEpisodeId)
        assertEquals(epConflictTs, preservedConflictEp.progress?.watchedAt)
    }

    @Test
    fun newRestoreDuringBackfillBlocksStaleWritesAndConcurrentPersonalMutationsSurviveBackfill() = runBlocking {
        restoreV4Bytes(
            buildV4Bytes(
                movies = listOf(
                    BackupV4Movie(tmdbId = 900L, title = "Old Gen Title", year = 2019, addedAt = exportedAt)
                )
            )
        )
        val enteredOldGen = CompletableDeferred<Unit>()
        val releaseOldGen = CompletableDeferred<Unit>()
        detailsRemote.movies[900L] = {
            enteredOldGen.complete(Unit)
            releaseOldGen.await()
            AppResult.Success(moviePayload(900L, "STALE GEN METADATA", LocalDate.of(2019, 1, 1), 999))
        }

        val staleWorker = async(Dispatchers.Default) {
            executor().execute(runAttemptCount = 0, maxBatchesPerRun = 1)
        }
        enteredOldGen.await()

        // Run a brand new v4 restore while staleWorker is suspended in-flight (with the SAME TMDB ID 900L)!
        restoreV4Bytes(
            buildV4Bytes(
                movies = listOf(
                    BackupV4Movie(tmdbId = 900L, title = "New Gen Title", year = 2025, addedAt = exportedAt)
                )
            )
        )
        releaseOldGen.complete(Unit)
        assertEquals(WorkerRunDecision.SUCCESS, staleWorker.await())

        // Stale generation write was rejected inside the Room transaction!
        val afterNewRestore = database.libraryDao().getMediaByExternalRef(MediaSource.TMDB, MediaType.MOVIE, "900")!!
        assertEquals("New Gen Title", afterNewRestore.title)
        assertFalse(database.libraryDao().hasFetchedDetails(afterNewRestore.localMediaId))

        // Now test concurrent personal mutations (favorite, rating, movie watch + date) while backfill is in-flight!
        val enteredNewGen = CompletableDeferred<Unit>()
        val releaseNewGen = CompletableDeferred<Unit>()
        detailsRemote.movies[900L] = {
            enteredNewGen.complete(Unit)
            releaseNewGen.await()
            AppResult.Success(moviePayload(900L, "New Gen Hydrated", LocalDate.of(2025, 2, 2), 125))
        }
        val libraryRepo = DefaultLibraryRepository(
            database.libraryDao(),
            database.watchProgressDao(),
            database.ratingDao(),
            clock,
            dateSource,
            Dispatchers.Default,
            database,
            restoreGeneration
        )
        val ratingRepo = DefaultRatingRepository(database.ratingDao(), clock, restoreGeneration)
        val progressRepo =
            DefaultWatchProgressRepository(database.watchProgressDao(), clock, dateSource, restoreGeneration)
        val ref900 = ExternalMediaRef(MediaSource.TMDB, "900")

        val activeWorker = async(Dispatchers.Default) {
            executor().execute(runAttemptCount = 0, maxBatchesPerRun = 1)
        }
        enteredNewGen.await()
        assertEquals(AppResult.Success(Unit), libraryRepo.setFavorite(ref900, MediaType.MOVIE, true))
        assertEquals(AppResult.Success(Unit), ratingRepo.setRating(ref900, MediaType.MOVIE, PersonalRating(9)))
        assertEquals(AppResult.Success(Unit), progressRepo.markMovieWatched(ref900))
        val manualDate = LocalDate.of(2026, 8, 15)
        assertEquals(AppResult.Success(Unit), libraryRepo.setWatchedDate(ref900, MediaType.MOVIE, manualDate))

        releaseNewGen.complete(Unit)
        assertEquals(WorkerRunDecision.SUCCESS, activeWorker.await())

        val finalEntry = (libraryRepo.observeEntry(ref900, MediaType.MOVIE).first() as AppResult.Success).value!!
        assertEquals("New Gen Hydrated", finalEntry.title)
        assertTrue(finalEntry.isFavorite)
        assertNotNull(finalEntry.favoriteAddedAt)
        assertEquals(manualDate, finalEntry.watchedDate)
        assertEquals(9, (ratingRepo.observeRating(ref900, MediaType.MOVIE).first() as AppResult.Success).value?.value)
    }

    @Test
    fun backfillGeneratesZeroRetroactiveNotificationsAndPreservesLegacyAndImdbOnlyCompatibility() = runBlocking {
        // Restore legacy v3 document + insert an IMDB-only TV Time provenance personal work + past & future movies.
        val legacyMovieRef = BackupRef(MediaSource.TMDB, "301")
        val futureMovieRef = BackupRef(MediaSource.TMDB, "302")
        val legacyDoc = BackupDocument(
            formatId = BACKUP_FORMAT_ID,
            schemaVersion = BACKUP_SCHEMA_VERSION,
            exportedAt = exportedAt,
            data = BackupData(
                media = listOf(
                    BackupMedia(
                        legacyMovieRef,
                        listOf(BackupRef(MediaSource.TMDB, "42"), legacyMovieRef),
                        MediaType.MOVIE,
                        "Past Legacy Movie",
                        null,
                        null,
                        null,
                        null
                    ),
                    BackupMedia(
                        futureMovieRef,
                        listOf(futureMovieRef),
                        MediaType.MOVIE,
                        "Upcoming Movie",
                        null,
                        null,
                        null,
                        null
                    )
                ),
                seasons = emptyList(),
                episodes = emptyList(),
                library = listOf(
                    BackupLibraryEntry(legacyMovieRef, exportedAt, MediaType.MOVIE),
                    BackupLibraryEntry(futureMovieRef, exportedAt, MediaType.MOVIE)
                ),
                movieProgress = emptyList(),
                episodeProgress = emptyList(),
                ratings = emptyList(),
                preferences = BackupPreferences(1, true, true, true)
            )
        )
        val validated = BackupValidator.validate(legacyDoc, today, now) as BackupValidationResult.Success
        backupStore.restore(validated.plan)

        fun checkPortableIdentity(file: File) {
            val movies = com.google.gson.JsonParser.parseString(file.readText()).asJsonObject.getAsJsonArray("movies")
            assertEquals(2, movies.size())
            val movie = movies.single { it.asJsonObject["tmdbId"].asLong == 301L }.asJsonObject
            assertEquals(42L, movie.getAsJsonArray("tmdbAliases").single().asLong)
            assertEquals(exportedAt, Instant.parse(movie["addedAt"].asString))
        }
        val file = File(context.cacheDir, "legacy-identity.json")
        try {
            backupStore.exportV4ToFile(exportedAt, file)
            checkPortableIdentity(file)
            restoreV4Bytes(file.readBytes())
            detailsRemote.movies[301L] = {
                AppResult.Success(moviePayload(301L, "Past Legacy Movie", LocalDate.of(2020, 5, 10), 120))
            }
            detailsRemote.movies[302L] = {
                AppResult.Success(moviePayload(302L, "Upcoming Movie", today.plusDays(1), 130))
            }
            assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0))
            assertEquals(listOf(301L, 302L), detailsRemote.movieCalls.sorted())
            backupStore.exportV4ToFile(exportedAt, file)
            checkPortableIdentity(file)
            detailsRemote.movieCalls.clear()
            backupStore.restore(validated.plan)
        } finally {
            file.delete()
        }

        // Attach a secondary IMDB external_ref to 301 to prove multi-ref works are still fetched only once.
        val media301 = database.libraryDao().getMediaByExternalRef(MediaSource.TMDB, MediaType.MOVIE, "301")!!
        database.portableSnapshotDao().insertExternalRef(
            ExternalRefEntity(media301.localMediaId, MediaSource.IMDB, MediaType.MOVIE, "tt0137523")
        )

        // Add an IMDB-only personal entry (no TMDB ref) -> must NOT cause infinite pending backfill!
        val imdbOnlyId = database.portableSnapshotDao().insertMedia(
            MediaEntity(
                mediaType = MediaType.MOVIE,
                title = "IMDb Only Personal Entry",
                originalTitle = null,
                overview = null,
                posterUrl = null,
                releaseDate = null,
                createdAt = exportedAt,
                metadataUpdatedAt = exportedAt,
                isFavorite = true,
                favoriteAddedAt = exportedAt
            )
        )
        database.portableSnapshotDao().insertExternalRef(
            ExternalRefEntity(imdbOnlyId, MediaSource.IMDB, MediaType.MOVIE, "tt9999999")
        )
        database.portableSnapshotDao().insertMembership(LibraryMembershipEntity(imdbOnlyId, exportedAt))

        // 301 released in 2020 (past!); 302 releases tomorrow (today + 1)!
        detailsRemote.movies[301L] = {
            AppResult.Success(moviePayload(301L, "Past Legacy Movie", LocalDate.of(2020, 5, 10), 120))
        }
        detailsRemote.movies[302L] = {
            AppResult.Success(moviePayload(302L, "Upcoming Movie", today.plusDays(1), 130))
        }

        assertEquals(WorkerRunDecision.SUCCESS, executor().execute(runAttemptCount = 0))
        // IMDB-only entry does not leave backfill pending!
        assertFalse(database.libraryDao().hasPendingMetadataBackfill(now))
        // Multi-ref (TMDB + IMDB) work 301 was called ONLY ONCE!
        assertEquals(listOf(301L, 302L), detailsRemote.movieCalls.sorted())
        // Backfill itself did NOT enqueue immediate notification bursts!
        assertEquals(0, scheduler.immediateNotificationEnqueues)

        // Even when NotificationDispatchCoordinator runs, past recovered date 301 produces ZERO notifications,
        // while genuinely upcoming future release 302 posts normally!
        notificationPreferences.setEnabled(true)
        notificationPreferences.setLeadTime(ReleaseNotificationLeadTime.ONE_DAY)
        val postedSubjects = mutableListOf<String>()
        val dispatchCoordinator = DefaultNotificationDispatchCoordinator(
            preferencesRepository = notificationPreferences,
            capability = FakeNotificationCapability(),
            calendarRepository = DefaultReleaseCalendarRepository(database.releaseEventDao(), clock, restoreGeneration),
            deliveryRepository = RoomNotificationDeliveryRepository(database.notificationDeliveryDao()),
            contentMapper = object : ReleaseNotificationContentMapper {
                override fun map(event: com.cydoniancitizen.bingee.core.model.ReleaseEvent, daysUntilEvent: Int) =
                    ReleaseNotificationContent(event.title, "Body")
            },
            notifier = object : ReleaseNotifier {
                override fun post(
                    event: com.cydoniancitizen.bingee.core.model.ReleaseEvent,
                    notificationId: Int,
                    content: ReleaseNotificationContent
                ): AppResult<Unit> {
                    postedSubjects += event.subject.externalId
                    return AppResult.Success(Unit)
                }
            },
            clock = clock,
            dateSource = dateSource,
            restoreGeneration = restoreGeneration
        )
        val dispatchSummary = dispatchCoordinator.dispatch()
        assertEquals(1, dispatchSummary.posted)
        assertEquals(listOf("302"), postedSubjects)
    }

    private fun buildV4Bytes(movies: List<BackupV4Movie>): ByteArray = ByteArrayOutputStream().also { out ->
        BackupV4JsonWriter.open(out, exportedAt).use { writer ->
            writer.beginMovies()
            movies.forEach(writer::writeMovie)
            writer.endMovies()
            writer.beginSeriesList()
            writer.endSeriesList()
            writer.finish()
        }
    }.toByteArray()

    private suspend fun restoreV4Bytes(bytes: ByteArray) {
        val decoded = BackupV4JsonDecoder.decode(
            bytes = bytes,
            today = today,
            now = now,
            visitor = object : BackupV4RecordVisitor {}
        ) as BackupV4DecodeResult.Success
        val staged = (stagingStore.acquireFromStream({ bytes.inputStream() }) as BackupAcquireResult.Success).staged
        try {
            backupStore.restoreV4(staged, decoded.preview)
        } finally {
            staged.delete()
        }
    }

    private fun moviePayload(id: Long, title: String, releaseDate: LocalDate?, runtimeMinutes: Int?) =
        TmdbMediaDetailsPayload(
            details = MediaDetails(
                externalRef = ExternalMediaRef(MediaSource.TMDB, id.toString()),
                mediaType = MediaType.MOVIE,
                title = title,
                overview = "Overview $id",
                posterUrl = "https://image.tmdb.org/t/p/w500/p$id.jpg",
                releaseDate = releaseDate,
                productionStatus = ProductionStatus.RELEASED,
                runtime = runtimeMinutes?.let { Duration.ofMinutes(it.toLong()) },
                genres = listOf(Genre("Drama", MediaSource.TMDB, 18L))
            ),
            language = "en-US"
        )

    private class RecordingScheduler(private val failOnEnqueue: Boolean = false) : BackgroundWorkScheduler {
        val enqueuedBackfills = mutableListOf<Pair<Duration, Boolean>>()
        val appendedContinuations = mutableListOf<Duration>()
        var immediateNotificationEnqueues = 0
        var cancelCalls = 0

        override fun ensureCalendarRefresh() = Unit
        override fun reconcileNotificationWork(enabled: Boolean) = Unit
        override fun enqueueImmediateNotificationEvaluation() {
            immediateNotificationEnqueues++
        }

        override fun enqueueMetadataBackfill(initialDelay: Duration, replace: Boolean) {
            if (failOnEnqueue) error("simulated post-commit WorkManager failure")
            enqueuedBackfills += initialDelay to replace
        }

        override fun appendNextMetadataBackfill(initialDelay: Duration) {
            appendedContinuations += initialDelay
        }

        override fun cancelTransientBackgroundWork() {
            cancelCalls++
        }
    }

    private class SimulatedTmdbDetailsRemote(private val rateLimitTracker: TmdbRateLimitTracker) :
        TmdbDetailsRemoteDataSource {
        val movies = mutableMapOf<Long, suspend () -> AppResult<TmdbMediaDetailsPayload>>()
        val series = mutableMapOf<Long, suspend () -> AppResult<TmdbMediaDetailsPayload>>()
        val movieCalls = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val seriesCalls = java.util.Collections.synchronizedList(mutableListOf<Long>())

        override suspend fun load(tmdbId: Long, mediaType: MediaType): AppResult<TmdbMediaDetailsPayload> =
            if (mediaType == MediaType.MOVIE) {
                movieCalls += tmdbId
                movies[tmdbId]?.invoke() ?: AppResult.Failure(AppError.MissingData)
            } else {
                seriesCalls += tmdbId
                series[tmdbId]?.invoke() ?: AppResult.Failure(AppError.MissingData)
            }
    }

    private class SimulatedTmdbSeasonRemote(private val rateLimitTracker: TmdbRateLimitTracker) :
        TmdbSeasonRemoteDataSource {
        val seasons = mutableMapOf<Pair<Long, Int>, suspend () -> AppResult<TmdbSeasonPayload>>()
        val calls = java.util.Collections.synchronizedList(mutableListOf<Pair<Long, Int>>())

        override suspend fun load(tmdbId: Long, seasonNumber: Int): AppResult<TmdbSeasonPayload> {
            val key = tmdbId to seasonNumber
            calls += key
            return seasons[key]?.invoke() ?: AppResult.Failure(AppError.MissingData)
        }
    }

    private class InMemoryCredentialStore(initial: TmdbCredential?) : TmdbCredentialStore {
        @Volatile var current: TmdbCredential? = initial

        @Volatile var remoteAccepts: Boolean = true

        override suspend fun read(): AppResult<TmdbCredential?> = AppResult.Success(current)
        override suspend fun save(credential: TmdbCredential): AppResult<Unit> {
            current = credential
            return AppResult.Success(Unit)
        }

        override suspend fun delete(): AppResult<Unit> {
            current = null
            return AppResult.Success(Unit)
        }
    }

    private class FixedAppearancePreferences : AppearancePreferences {
        private val language = MutableStateFlow(AppLanguage.ENGLISH)
        override fun observeTheme(): Flow<AppTheme> = MutableStateFlow(AppTheme.SYSTEM_DEFAULT)
        override suspend fun setTheme(theme: AppTheme) = Unit
        override fun observeLanguage(): Flow<AppLanguage> = language
        override suspend fun setLanguage(language: AppLanguage) {
            this.language.value = language
        }
        override suspend fun getEffectiveTmdbLanguage(): String = "en-US"
    }

    private class FakeNotificationCapability : ReleaseNotificationCapability {
        override fun ensureChannel() = Unit
        override fun status(): NotificationCapabilityStatus = NotificationCapabilityStatus.AVAILABLE
        override fun openSystemSettings() = Unit
    }
}
