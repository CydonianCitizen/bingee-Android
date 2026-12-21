package com.cydoniancitizen.bingee.data.importexport

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cydoniancitizen.bingee.core.credential.TmdbCredential
import com.cydoniancitizen.bingee.core.credential.TmdbCredentialValidator
import com.cydoniancitizen.bingee.core.model.Episode
import com.cydoniancitizen.bingee.core.model.ExternalMediaRef
import com.cydoniancitizen.bingee.core.model.Genre
import com.cydoniancitizen.bingee.core.model.HistoryContext
import com.cydoniancitizen.bingee.core.model.HistoryPageQuery
import com.cydoniancitizen.bingee.core.model.HistorySnapshotQuery
import com.cydoniancitizen.bingee.core.model.LibraryProgress
import com.cydoniancitizen.bingee.core.model.MediaDetails
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.core.model.ProductionStatus
import com.cydoniancitizen.bingee.core.model.Season
import com.cydoniancitizen.bingee.core.model.SeriesMetadataState
import com.cydoniancitizen.bingee.core.model.SeriesTrackingState
import com.cydoniancitizen.bingee.core.result.AppError
import com.cydoniancitizen.bingee.core.result.AppResult
import com.cydoniancitizen.bingee.data.CacheFreshnessPolicy
import com.cydoniancitizen.bingee.data.background.MetadataBackfillWorkerExecutor
import com.cydoniancitizen.bingee.data.background.WorkerRunDecision
import com.cydoniancitizen.bingee.data.calendar.DefaultReleaseCalendarRepository
import com.cydoniancitizen.bingee.data.calendar.ReleaseEventProjector
import com.cydoniancitizen.bingee.data.calendar.RoomMetadataCalendarStore
import com.cydoniancitizen.bingee.data.credential.DefaultTmdbCredentialRepository
import com.cydoniancitizen.bingee.data.credential.TmdbCredentialStore
import com.cydoniancitizen.bingee.data.details.DefaultMediaDetailsRepository
import com.cydoniancitizen.bingee.data.library.DefaultLibraryRepository
import com.cydoniancitizen.bingee.data.library.local.BingeeDatabase
import com.cydoniancitizen.bingee.data.library.local.EpisodeWatchProgressEntity
import com.cydoniancitizen.bingee.data.library.local.LibraryMembershipEntity
import com.cydoniancitizen.bingee.data.library.local.MediaRatingEntity
import com.cydoniancitizen.bingee.data.library.local.MovieWatchProgressEntity
import com.cydoniancitizen.bingee.data.library.local.SeriesStateOverrideEntity
import com.cydoniancitizen.bingee.data.library.local.SeriesWatchProgressEntity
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
import com.cydoniancitizen.bingee.domain.model.StatisticsMediaScope
import com.cydoniancitizen.bingee.domain.model.calculateTasteStatistics
import com.cydoniancitizen.bingee.domain.model.calculateWatchedStatistics
import com.cydoniancitizen.bingee.testutil.TestCalendarDateSource
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Section 12 Functional End-to-End Verification:
 * 1. Export JSON v4 from a rich populated source database.
 * 2. Restore completely offline into a clean destination database (TMDB calls forbidden during restore).
 * 3. Independent SQLite verification of all personal data.
 * 4. Verification of temporarily incomplete Watch Time / Taste / Calendar while explicit completions stay recognizable.
 * 5. Progressive metadata reconstruction via simulated TMDB (including a legitimate TMDB title/year update).
 * 6. Independent SQLite verification proving 100% of personal data remained immutable after backfill.
 * 7. Automatic live Room Flow updates for Watch Time, Statistics, Taste, posters, episodes, and Release Calendar.
 * 8. Re-export JSON v4 and verify personal-data equivalence (distinguishing only the legitimate TMDB title/year update).
 */
@RunWith(AndroidJUnit4::class)
class BackupV4Phase4EndToEndTest {
    private lateinit var context: Context
    private lateinit var sourceDb: BingeeDatabase
    private lateinit var targetDb: BingeeDatabase
    private lateinit var exportFile: File
    private lateinit var reExportFile: File

    private val today = LocalDate.of(2026, 8, 20)
    private val now = Instant.parse("2026-08-20T15:00:00Z")
    private val exportedAt = Instant.parse("2026-08-20T14:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        sourceDb = Room.inMemoryDatabaseBuilder(context, BingeeDatabase::class.java).build()
        targetDb = Room.inMemoryDatabaseBuilder(context, BingeeDatabase::class.java).build()
        exportFile = File(context.cacheDir, "phase4-e2e-export1.json")
        reExportFile = File(context.cacheDir, "phase4-e2e-export2.json")
    }

    @After
    fun tearDown() {
        exportFile.delete()
        reExportFile.delete()
        sourceDb.close()
        targetDb.close()
    }

    @Test
    fun fullEightStepEndToEndExportOfflineRestoreBackfillLiveFlowStatsAndReExport() = runBlocking {
        val dateSource = TestCalendarDateSource(today)
        val genreSciFi = Genre("Science Fiction", MediaSource.TMDB, 878L)
        val genreDrama = Genre("Drama", MediaSource.TMDB, 18L)
        val genreComedy = Genre("Comedy", MediaSource.TMDB, 35L)

        // Timestamps & personal dates
        val tAdded1 = Instant.parse("2026-01-10T10:00:00Z")
        val tAdded2 = Instant.parse("2026-02-12T11:30:00Z")
        val tFav1 = Instant.parse("2026-03-01T08:15:00Z")
        val tWatchMovie1 = Instant.parse("2026-03-15T21:00:00Z")
        val dWatchMovie1 = LocalDate.of(2026, 3, 14) // explicit personal watchedDate!
        val tWatchMovieOut = Instant.parse("2026-04-05T19:45:00Z")
        val tEp1 = Instant.parse("2026-05-01T20:00:00Z")
        val tEp2 = Instant.parse("2026-05-02T20:00:00Z")
        val tSpecial = Instant.parse("2026-05-03T20:00:00Z")
        val tCompletedSeries = Instant.parse("2026-05-02T21:00:00Z")
        val dCompletedSeries = LocalDate.of(2026, 5, 2) // explicit series completion watchedDate!
        val tAbandonedEp = Instant.parse("2026-06-10T22:00:00Z")
        val tRatedAt = Instant.parse("2026-06-15T12:00:00Z")
        val tRatedUpdated = Instant.parse("2026-06-16T12:00:00Z")

        // Deterministic TMDB catalog used both to seed sourceDb and (with offline gate) to hydrate targetDb!
        // Movie 1002 receives a legitimate TMDB title/year update ("Dune Part Two" 2023 -> "Dune: Part Two" 2024)
        // during Step 5 to verify distinguishing legitimate catalog updates from immutable personal data.
        var useUpdatedCatalogTitleYear = false
        var remoteLockedOffline = false

        val detailsCatalog = mapOf<Pair<Long, MediaType>, () -> TmdbMediaDetailsPayload>(
            // 1001: In-library watched + favorite + rated movie with known runtime (148m) + personal watchedDate
            (1001L to MediaType.MOVIE) to {
                TmdbMediaDetailsPayload(
                    details = MediaDetails(
                        externalRef = ExternalMediaRef(MediaSource.TMDB, "1001"),
                        mediaType = MediaType.MOVIE,
                        title = "Inception",
                        overview = "Dream heist thriller",
                        posterUrl = "https://image.tmdb.org/t/p/w500/inception.jpg",
                        releaseDate = LocalDate.of(2010, 7, 16),
                        productionStatus = ProductionStatus.RELEASED,
                        runtime = Duration.ofMinutes(148),
                        genres = listOf(genreSciFi, genreDrama)
                    ),
                    language = "en-US"
                )
            },
            // 1002: Out-of-library watched movie with known runtime (166m), undergoes legitimate TMDB title/year fix
            (1002L to MediaType.MOVIE) to {
                val release = if (useUpdatedCatalogTitleYear) LocalDate.of(2024, 3, 1) else LocalDate.of(2023, 11, 3)
                val title = if (useUpdatedCatalogTitleYear) "Dune: Part Two" else "Dune Part Two"
                TmdbMediaDetailsPayload(
                    details = MediaDetails(
                        externalRef = ExternalMediaRef(MediaSource.TMDB, "1002"),
                        mediaType = MediaType.MOVIE,
                        title = title,
                        overview = "Arrakis epic",
                        posterUrl = "https://image.tmdb.org/t/p/w500/dune2.jpg",
                        releaseDate = release,
                        productionStatus = ProductionStatus.RELEASED,
                        runtime = Duration.ofMinutes(166),
                        genres = listOf(genreSciFi)
                    ),
                    language = "en-US"
                )
            },
            // 1003: In-library upcoming movie (unwatched, future releaseDate -> projects into Release Calendar!)
            (1003L to MediaType.MOVIE) to {
                TmdbMediaDetailsPayload(
                    details = MediaDetails(
                        externalRef = ExternalMediaRef(MediaSource.TMDB, "1003"),
                        mediaType = MediaType.MOVIE,
                        title = "Future Odyssey",
                        overview = "Upcoming sci-fi",
                        posterUrl = "https://image.tmdb.org/t/p/w500/future.jpg",
                        releaseDate = today.plusDays(5),
                        productionStatus = ProductionStatus.POST_PRODUCTION,
                        runtime = Duration.ofMinutes(130),
                        genres = listOf(genreSciFi)
                    ),
                    language = "en-US"
                )
            },
            // 2001: Explicitly completed series with Season 0 special (30m) + regular episodes (48m, 62m)
            (2001L to MediaType.SERIES) to {
                val ref = ExternalMediaRef(MediaSource.TMDB, "2001")
                TmdbMediaDetailsPayload(
                    details = MediaDetails(
                        externalRef = ref,
                        mediaType = MediaType.SERIES,
                        title = "Severance Mini",
                        overview = "Work-life split",
                        posterUrl = "https://image.tmdb.org/t/p/w500/sev.jpg",
                        releaseDate = LocalDate.of(2022, 2, 18),
                        productionStatus = ProductionStatus.ENDED,
                        genres = listOf(genreDrama, genreSciFi)
                    ),
                    seasons = listOf(
                        Season(ref, ExternalMediaRef(MediaSource.TMDB, "20010"), 0, "Specials", episodeCount = 1),
                        Season(ref, ExternalMediaRef(MediaSource.TMDB, "20011"), 1, "Season 1", episodeCount = 2)
                    ),
                    language = "en-US"
                )
            },
            // 2002: Abandoned in-library series (1 watched 25m episode, 1 unwatched aired 28m episode)
            (2002L to MediaType.SERIES) to {
                val ref = ExternalMediaRef(MediaSource.TMDB, "2002")
                TmdbMediaDetailsPayload(
                    details = MediaDetails(
                        externalRef = ref,
                        mediaType = MediaType.SERIES,
                        title = "Dropped Sitcom",
                        overview = "Abandoned comedy",
                        posterUrl = "https://image.tmdb.org/t/p/w500/sitcom.jpg",
                        releaseDate = LocalDate.of(2021, 9, 1),
                        productionStatus = ProductionStatus.RETURNING_SERIES,
                        genres = listOf(genreComedy)
                    ),
                    seasons = listOf(
                        Season(ref, ExternalMediaRef(MediaSource.TMDB, "20021"), 1, "Season 1", episodeCount = 2)
                    ),
                    language = "en-US"
                )
            },
            // 2003: Out-of-library rated + favorite series (0 watched episodes)
            (2003L to MediaType.SERIES) to {
                val ref = ExternalMediaRef(MediaSource.TMDB, "2003")
                TmdbMediaDetailsPayload(
                    details = MediaDetails(
                        externalRef = ref,
                        mediaType = MediaType.SERIES,
                        title = "Out-Of-Library Favorite Show",
                        overview = "Rated outside library",
                        posterUrl = "https://image.tmdb.org/t/p/w500/outshow.jpg",
                        releaseDate = LocalDate.of(2020, 4, 10),
                        productionStatus = ProductionStatus.ENDED,
                        genres = listOf(genreDrama)
                    ),
                    seasons = listOf(
                        Season(ref, ExternalMediaRef(MediaSource.TMDB, "20031"), 1, "Season 1", episodeCount = 1)
                    ),
                    language = "en-US"
                )
            }
        )

        val seasonCatalog = mapOf<Pair<Long, Int>, () -> TmdbSeasonPayload>(
            (2001L to 0) to {
                val sRef = ExternalMediaRef(MediaSource.TMDB, "20010")
                val mRef = ExternalMediaRef(MediaSource.TMDB, "2001")
                TmdbSeasonPayload(
                    season = Season(mRef, sRef, 0, "Specials", episodeCount = 1),
                    episodes = listOf(
                        Episode(
                            mRef,
                            sRef,
                            ExternalMediaRef(MediaSource.TMDB, "200101"),
                            0,
                            1,
                            "Behind the Scenes",
                            airDate = LocalDate.of(2022, 3, 1),
                            runtime = Duration.ofMinutes(30)
                        )
                    ),
                    language = "en-US"
                )
            },
            (2001L to 1) to {
                val sRef = ExternalMediaRef(MediaSource.TMDB, "20011")
                val mRef = ExternalMediaRef(MediaSource.TMDB, "2001")
                TmdbSeasonPayload(
                    season = Season(mRef, sRef, 1, "Season 1", episodeCount = 2),
                    episodes = listOf(
                        Episode(
                            mRef,
                            sRef,
                            ExternalMediaRef(MediaSource.TMDB, "200111"),
                            1,
                            1,
                            "Good News About Hell",
                            airDate = LocalDate.of(2022, 2, 18),
                            runtime = Duration.ofMinutes(48)
                        ),
                        Episode(
                            mRef,
                            sRef,
                            ExternalMediaRef(MediaSource.TMDB, "200112"),
                            1,
                            2,
                            "Half Loop",
                            airDate = LocalDate.of(2022, 2, 25),
                            runtime = Duration.ofMinutes(62)
                        )
                    ),
                    language = "en-US"
                )
            },
            (2002L to 1) to {
                val sRef = ExternalMediaRef(MediaSource.TMDB, "20021")
                val mRef = ExternalMediaRef(MediaSource.TMDB, "2002")
                TmdbSeasonPayload(
                    season = Season(mRef, sRef, 1, "Season 1", episodeCount = 2),
                    episodes = listOf(
                        Episode(
                            mRef,
                            sRef,
                            ExternalMediaRef(MediaSource.TMDB, "200211"),
                            1,
                            1,
                            "Pilot Joke",
                            airDate = LocalDate.of(2021, 9, 1),
                            runtime = Duration.ofMinutes(25)
                        ),
                        Episode(
                            mRef,
                            sRef,
                            ExternalMediaRef(MediaSource.TMDB, "200212"),
                            1,
                            2,
                            "Unwatched Joke",
                            airDate = LocalDate.of(2021, 9, 8),
                            runtime = Duration.ofMinutes(28)
                        )
                    ),
                    language = "en-US"
                )
            },
            (2003L to 1) to {
                val sRef = ExternalMediaRef(MediaSource.TMDB, "20031")
                val mRef = ExternalMediaRef(MediaSource.TMDB, "2003")
                TmdbSeasonPayload(
                    season = Season(mRef, sRef, 1, "Season 1", episodeCount = 1),
                    episodes = listOf(
                        Episode(
                            mRef,
                            sRef,
                            ExternalMediaRef(MediaSource.TMDB, "200311"),
                            1,
                            1,
                            "Only Episode",
                            airDate = LocalDate.of(2020, 4, 10),
                            runtime = Duration.ofMinutes(50)
                        )
                    ),
                    language = "en-US"
                )
            }
        )

        // Seed sourceDb with full metadata + personal state
        val sourceMetaStore = RoomMetadataCalendarStore(
            sourceDb,
            sourceDb.detailsDao(),
            sourceDb.seriesDao(),
            sourceDb.releaseEventDao(),
            ReleaseEventProjector(),
            dateSource
        )
        detailsCatalog.forEach { (key, provider) ->
            val payload = provider()
            sourceMetaStore.storeDetails(
                ExternalMediaRef(MediaSource.TMDB, key.first.toString()),
                payload.details,
                payload.seasons,
                exportedAt,
                payload.language
            )
        }
        seasonCatalog.forEach { (key, provider) ->
            sourceMetaStore.storeSeason(
                ExternalMediaRef(MediaSource.TMDB, key.first.toString()),
                provider(),
                exportedAt
            )
        }
        val sSnap = sourceDb.portableSnapshotDao()
        fun sourceMediaId(id: Long, type: MediaType) = runBlocking {
            sourceDb.libraryDao().getMediaByExternalRef(MediaSource.TMDB, type, id.toString())!!.localMediaId
        }
        val m1001 = sourceMediaId(1001L, MediaType.MOVIE)
        val m1002 = sourceMediaId(1002L, MediaType.MOVIE)
        val m1003 = sourceMediaId(1003L, MediaType.MOVIE)
        val s2001 = sourceMediaId(2001L, MediaType.SERIES)
        val s2002 = sourceMediaId(2002L, MediaType.SERIES)
        val s2003 = sourceMediaId(2003L, MediaType.SERIES)

        // Library memberships (1002 and 2003 stay OUTSIDE library!)
        sSnap.insertMemberships(
            listOf(
                LibraryMembershipEntity(m1001, tAdded1),
                LibraryMembershipEntity(m1003, tAdded2),
                LibraryMembershipEntity(s2001, tAdded1),
                LibraryMembershipEntity(s2002, tAdded2)
            )
        )
        // Favorites
        sourceDb.libraryDao().updateFavoriteState(MediaSource.TMDB, MediaType.MOVIE, "1001", true, tFav1)
        sourceDb.libraryDao().updateFavoriteState(MediaSource.TMDB, MediaType.SERIES, "2003", true, tFav1)
        // Watched movies + personal date
        sSnap.insertMovieProgressBatch(
            listOf(
                MovieWatchProgressEntity(m1001, tWatchMovie1, dWatchMovie1),
                MovieWatchProgressEntity(m1002, tWatchMovieOut, null)
            )
        )
        // Watched episodes (special + two regular with different runtimes + abandoned series episode)
        fun sourceEpId(extId: String) = runBlocking {
            sourceDb.seriesDao().getEpisodeForImport(MediaSource.TMDB, extId)!!.localEpisodeId
        }
        sSnap.insertEpisodeProgressBatch(
            listOf(
                EpisodeWatchProgressEntity(sourceEpId("200101"), tSpecial),
                EpisodeWatchProgressEntity(sourceEpId("200111"), tEp1),
                EpisodeWatchProgressEntity(sourceEpId("200112"), tEp2),
                EpisodeWatchProgressEntity(sourceEpId("200211"), tAbandonedEp)
            )
        )
        // Explicit series completion + personal date on 2001
        sSnap.insertSeriesProgress(SeriesWatchProgressEntity(s2001, dCompletedSeries, tCompletedSeries))
        // Abandoned override on 2002
        sSnap.insertSeriesStateOverride(SeriesStateOverrideEntity(s2002, isAbandoned = true))
        // Ratings
        sSnap.insertRatings(
            listOf(
                MediaRatingEntity(m1001, 9, tRatedAt, tRatedUpdated),
                MediaRatingEntity(s2001, 10, tRatedAt, tRatedAt),
                MediaRatingEntity(s2003, 7, tRatedAt, tRatedUpdated)
            )
        )

        val expectedPersonalOracle = readIndependentPersonalOracle(sourceDb)

        // =========================================================================
        // STEP 1: Export JSON v4
        // =========================================================================
        val sourceBackupStore = BackupDataStore(
            sourceDb,
            sourceDb.portableSnapshotDao(),
            sourceDb.releaseEventDao(),
            DataStoreReleaseNotificationPreferences(context, sourceDb, sourceDb.portableSnapshotDao()),
            PortableUserPreferencesStore(context, sourceDb, sourceDb.portableSnapshotDao())
        )
        val exportPreview = sourceBackupStore.exportV4ToFile(exportedAt, exportFile)
        assertEquals(3, exportPreview.movieCount)
        assertEquals(3, exportPreview.seriesCount)
        assertEquals(4, exportPreview.watchedEpisodeCount)

        // =========================================================================
        // STEP 2: Restore completely offline (any TMDB access throws!)
        // =========================================================================
        remoteLockedOffline = true
        val targetGeneration = RestoreGeneration()
        val targetBackupStore = BackupDataStore(
            targetDb,
            targetDb.portableSnapshotDao(),
            targetDb.releaseEventDao(),
            DataStoreReleaseNotificationPreferences(context, targetDb, targetDb.portableSnapshotDao()),
            PortableUserPreferencesStore(context, targetDb, targetDb.portableSnapshotDao()),
            targetGeneration
        )
        val stagingStore = BackupStagingFileStore(context)
        val staged = (
            stagingStore.acquireFromStream({
                exportFile.inputStream()
            }) as BackupAcquireResult.Success
            ).staged
        try {
            targetBackupStore.restoreV4(staged, exportPreview)
        } finally {
            staged.delete()
        }

        // =========================================================================
        // STEP 3: Independent verification of personal data right after offline restore
        // =========================================================================
        val postRestoreOracle = readIndependentPersonalOracle(targetDb)
        assertEquals(expectedPersonalOracle, postRestoreOracle)

        // =========================================================================
        // STEP 4: Verify temporarily incomplete statistics & explicit completion recognition
        // =========================================================================
        val targetLibraryRepo = DefaultLibraryRepository(
            targetDb.libraryDao(),
            targetDb.watchProgressDao(),
            targetDb.ratingDao(),
            clock,
            dateSource,
            Dispatchers.Default,
            targetDb,
            targetGeneration
        )
        val targetCalendarRepo = DefaultReleaseCalendarRepository(
            targetDb.releaseEventDao(),
            clock,
            targetGeneration
        )

        val preBackfillViewing = (targetLibraryRepo.observePersonalViewing().first() as AppResult.Success).value
        val preStats = calculateWatchedStatistics(preBackfillViewing, ZoneOffset.UTC, today, 2026)
        val preTaste = calculateTasteStatistics(preBackfillViewing, StatisticsMediaScope.ALL)

        // Personal counts & ratings are already exact offline, while runtimes/genres/calendar are incomplete!
        assertEquals(2, preStats.moviesWatchedCount)
        // Explicit series completion recognized while MISSING; 3 regular watched episodes exclude the special.
        assertEquals(1, preStats.tvSeriesCompletedCount)
        assertEquals(3, preStats.episodesWatchedCount)
        assertEquals(0L, preStats.watchTimeMinutes)
        assertTrue(preStats.isWatchTimeIncomplete)
        assertTrue(preTaste.rankedGenres.isEmpty())
        assertTrue((targetCalendarRepo.observeEvents(today).first() as AppResult.Success).value.isEmpty())

        val preEntries = (targetLibraryRepo.observeEntries().first() as AppResult.Success).value
        val preSeries2001 = preEntries.single { it.mediaRef.externalId == "2001" }
        assertEquals(SeriesTrackingState.WATCHED, preSeries2001.serialState)
        assertEquals(
            SeriesMetadataState.MISSING,
            (preSeries2001.progress as LibraryProgress.Series).progress.metadataState
        )
        val preSeries2002 = preEntries.single { it.mediaRef.externalId == "2002" }
        assertEquals(SeriesTrackingState.ABANDONED, preSeries2002.serialState)

        suspend fun historySize(): Int {
            val query = HistorySnapshotQuery(
                HistoryPageQuery(null, HistoryContext(today, ZoneOffset.UTC)),
                restoreGeneration = targetGeneration.currentIdentity.generation
            )
            val snapshot = withTimeout(10_000) { targetLibraryRepo.observeHistory(query).first() }
            return (snapshot as AppResult.Success).value.page.items.size
        }
        val offlineHistorySize = historySize()
        assertTrue(offlineHistorySize >= 2)
        assertEquals(exportPreview, targetBackupStore.exportV4ToFile(exportedAt, reExportFile))
        assertTrue(exportFile.readBytes().contentEquals(reExportFile.readBytes()))

        // Keep a live Room Flow collector running BEFORE backfill to prove reactivity without restart.
        val liveCompleteViewing = async(Dispatchers.Default) {
            withTimeout(10_000) {
                targetLibraryRepo.observePersonalViewing().first { result ->
                    val list = (result as? AppResult.Success)?.value.orEmpty()
                    val stats = calculateWatchedStatistics(list, ZoneOffset.UTC, today, 2026)
                    val genres = calculateTasteStatistics(list, StatisticsMediaScope.ALL).rankedGenres
                    !stats.isWatchTimeIncomplete && stats.watchTimeMinutes == (148L + 166L + 48L + 62L + 25L) &&
                        genres.sumOf { it.titleCount } == 6
                }
            }
        }

        // =========================================================================
        // STEP 5: Metadata reconstruction via simulated TMDB (with legitimate title/year update on 1002)
        // =========================================================================
        remoteLockedOffline = false
        useUpdatedCatalogTitleYear = true

        val rateTracker = TmdbRateLimitTracker(clock)
        val appearance = object : AppearancePreferences {
            override fun observeTheme(): Flow<AppTheme> = MutableStateFlow(AppTheme.SYSTEM_DEFAULT)
            override suspend fun setTheme(theme: AppTheme) = Unit
            override fun observeLanguage(): Flow<AppLanguage> = MutableStateFlow(AppLanguage.ENGLISH)
            override suspend fun setLanguage(language: AppLanguage) = Unit
            override suspend fun getEffectiveTmdbLanguage(): String = "en-US"
        }
        val targetMetaStore = RoomMetadataCalendarStore(
            targetDb,
            targetDb.detailsDao(),
            targetDb.seriesDao(),
            targetDb.releaseEventDao(),
            ReleaseEventProjector(),
            dateSource,
            targetGeneration
        )
        val detailsRepo = DefaultMediaDetailsRepository(
            targetDb.detailsDao(),
            targetMetaStore,
            object : TmdbDetailsRemoteDataSource {
                override suspend fun load(tmdbId: Long, mediaType: MediaType): AppResult<TmdbMediaDetailsPayload> {
                    check(!remoteLockedOffline) { "TMDB called while offline!" }
                    return detailsCatalog[tmdbId to mediaType]?.let { AppResult.Success(it()) }
                        ?: AppResult.Failure(AppError.MissingData)
                }
            },
            CacheFreshnessPolicy(clock),
            clock,
            appearance,
            targetGeneration
        )
        val seriesRepo = DefaultSeriesRepository(
            targetDb.seriesDao(),
            targetMetaStore,
            object : TmdbSeasonRemoteDataSource {
                override suspend fun load(tmdbId: Long, seasonNumber: Int): AppResult<TmdbSeasonPayload> {
                    check(!remoteLockedOffline) { "TMDB season called while offline!" }
                    return seasonCatalog[tmdbId to seasonNumber]?.let { AppResult.Success(it()) }
                        ?: AppResult.Failure(AppError.MissingData)
                }
            },
            CacheFreshnessPolicy(clock),
            clock,
            dateSource,
            appearance,
            targetGeneration
        )
        val validJwt = "eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiJ0ZXN0In0.signature_token_value_12345"
        val credRepo = DefaultTmdbCredentialRepository(
            store = object : TmdbCredentialStore {
                override suspend fun read() = AppResult.Success(TmdbCredential(validJwt))
                override suspend fun save(credential: TmdbCredential) = AppResult.Success(Unit)
                override suspend fun delete() = AppResult.Success(Unit)
            },
            validator = TmdbCredentialValidator(),
            remoteValidator = object : TmdbCredentialRemoteValidator {
                override suspend fun validate(credential: TmdbCredential) = AppResult.Success(Unit)
            }
        )
        val backfillExecutor = MetadataBackfillWorkerExecutor(
            database = targetDb,
            libraryDao = targetDb.libraryDao(),
            detailsRepository = detailsRepo,
            seriesRepository = seriesRepo,
            credentialRepository = credRepo,
            scheduler = object : BackgroundWorkScheduler {
                override fun ensureCalendarRefresh() = Unit
                override fun reconcileNotificationWork(enabled: Boolean) = Unit
                override fun enqueueImmediateNotificationEvaluation() = Unit
            },
            rateLimitTracker = rateTracker,
            clock = clock,
            restoreGeneration = targetGeneration
        )

        assertTrue(targetDb.libraryDao().hasPendingMetadataBackfill(now))
        assertEquals(WorkerRunDecision.SUCCESS, backfillExecutor.execute(runAttemptCount = 0))
        assertFalse(targetDb.libraryDao().hasPendingMetadataBackfill(now))

        // =========================================================================
        // STEP 6: Independent verification of personal data AFTER backfill
        // =========================================================================
        val postBackfillOracle = readIndependentPersonalOracle(targetDb)
        // Personal data is 100% IDENTICAL bit-for-bit!
        assertEquals(expectedPersonalOracle, postBackfillOracle)
        // Distinguish legitimate TMDB catalog title/year update on Movie 1002:
        val updatedMovie1002 = targetDb.libraryDao()
            .getMediaByExternalRef(MediaSource.TMDB, MediaType.MOVIE, "1002")!!
        assertEquals("Dune: Part Two", updatedMovie1002.title)
        assertEquals(2024, updatedMovie1002.releaseYear)

        // =========================================================================
        // STEP 7: Verify Watch Time, Statistics, Taste, posters, episodes & Calendar via live Room Flows
        // =========================================================================
        val liveResult = (liveCompleteViewing.await() as AppResult.Success).value
        val postStats = calculateWatchedStatistics(liveResult, ZoneOffset.UTC, today, 2026)
        val postTaste = calculateTasteStatistics(liveResult, StatisticsMediaScope.ALL)

        assertFalse(postStats.isWatchTimeIncomplete)
        assertEquals(148L + 166L, postStats.movieWatchTimeMinutes)
        // Regular episodes only: 48m + 62m (2001) + 25m (abandoned 2002) = 135m (30m special excluded).
        assertEquals(48L + 62L + 25L, postStats.seriesWatchTimeMinutes)
        assertEquals(314L + 135L, postStats.watchTimeMinutes)
        assertEquals(2, postStats.moviesWatchedCount)
        assertEquals(1, postStats.tvSeriesCompletedCount)
        assertEquals(3, postStats.episodesWatchedCount)
        // Viewed rated cohort: 1001 (9) & 2001 (10).
        assertEquals(2, postStats.personalRatingStatistics.ratedTitleCount)
        assertEquals(9.5, postStats.personalRatingStatistics.averageRating!!, 0.001)

        // Taste genres populated (Sci-Fi: 1001, 1002, 2001 = 3; Drama: 1001, 2001 = 2; Comedy: 2002 = 1)
        assertEquals(listOf(878L, 18L, 35L), postTaste.rankedGenres.map { it.genreId })
        assertEquals(listOf(3, 2, 1), postTaste.rankedGenres.map { it.titleCount })

        // Calendar populated with upcoming movie 1003!
        val calendarEvents = (targetCalendarRepo.observeEvents(today).first() as AppResult.Success).value
        assertEquals(1, calendarEvents.size)
        assertEquals("1003", calendarEvents.single().mediaRef.externalId)
        assertEquals(today.plusDays(5), calendarEvents.single().eventDate)

        // Posters, episode titles, unwatched episodes, and SeriesMetadataState.COMPLETE populated!
        val postEntries = (targetLibraryRepo.observeEntries().first() as AppResult.Success).value
        val post2001 = postEntries.single { it.mediaRef.externalId == "2001" }
        assertNotNull(post2001.posterUrl)
        assertEquals(SeriesTrackingState.WATCHED, post2001.serialState)
        assertEquals(
            SeriesMetadataState.COMPLETE,
            (post2001.progress as LibraryProgress.Series).progress.metadataState
        )
        val post2002Seasons = (seriesRepo.observeSeasons(2002L).first() as AppResult.Success).value
        assertEquals(2, post2002Seasons.single().episodes.size) // Both watched #1 and newly hydrated unwatched #2!

        // =========================================================================
        // STEP 8: Re-export JSON v4 and verify personal equivalence
        // =========================================================================
        val reExportPreview = targetBackupStore.exportV4ToFile(exportedAt, reExportFile)
        assertEquals(exportPreview.copy(exportedAt = exportedAt), reExportPreview)

        val firstDecoded = decodeAllV4Records(exportFile.readBytes())
        val secondDecoded = decodeAllV4Records(reExportFile.readBytes())

        // Personal fields of every movie, series, and watched episode are 100% identical;
        // only Movie 1002's catalog title/year reflects the legitimate TMDB update!
        assertEquals(firstDecoded.series, secondDecoded.series)
        assertEquals(firstDecoded.episodesBySeries, secondDecoded.episodesBySeries)
        assertEquals(
            firstDecoded.movies.map { movie ->
                if (movie.tmdbId == 1002L) movie.copy(title = "Dune: Part Two", year = 2024) else movie
            },
            secondDecoded.movies
        )
        assertEquals(offlineHistorySize, historySize())

        suspend fun restoreAgain(preview: BackupV4Preview) {
            remoteLockedOffline = true
            val acquired = stagingStore.acquireFromStream({ reExportFile.inputStream() }) as BackupAcquireResult.Success
            try {
                val validated = BackupArchiveInspector.inspect(acquired.staged.file, today, now, 0)
                assertEquals(preview, (validated as BackupInspectResult.V4).preview)
                targetBackupStore.restoreV4(acquired.staged, preview)
            } finally {
                acquired.staged.delete()
            }
        }
        restoreAgain(reExportPreview)
        assertEquals(expectedPersonalOracle, readIndependentPersonalOracle(targetDb))
        remoteLockedOffline = false
        assertEquals(WorkerRunDecision.SUCCESS, backfillExecutor.execute(0, maxBatchesPerRun = 1, batchSize = 1))
        assertTrue(targetDb.libraryDao().hasPendingMetadataBackfill(now))
        val ref = ExternalMediaRef(MediaSource.TMDB, "1003")
        assertTrue(targetLibraryRepo.setFavorite(ref, MediaType.MOVIE, true) is AppResult.Success)
        val edited = expectedPersonalOracle.copy(
            movies = expectedPersonalOracle.movies.map {
                if (it.tmdbId == 1003L) it.copy(favorite = true, favoriteAddedAt = now.toString()) else it
            }
        )
        assertEquals(edited, readIndependentPersonalOracle(targetDb))
        val partial = targetBackupStore.exportV4ToFile(now, reExportFile)
        assertEquals(exportPreview.favoriteCount + 1, partial.favoriteCount)
        assertEquals(WorkerRunDecision.SUCCESS, backfillExecutor.execute(0))
        assertFalse(targetDb.libraryDao().hasPendingMetadataBackfill(now))
        assertEquals(edited, readIndependentPersonalOracle(targetDb))
        restoreAgain(targetBackupStore.exportV4ToFile(now, reExportFile))
        assertEquals(edited, readIndependentPersonalOracle(targetDb))
        assertEquals(offlineHistorySize, historySize())
    }

    /**
     * Independent personal-data snapshot queried directly from SQLite tables (excluding catalog title/year
     * so personal data immutability is verified independently of legitimate TMDB title/year corrections).
     */
    private data class PersonalMovieTruth(
        val tmdbId: Long,
        val addedAt: String?,
        val favorite: Boolean,
        val favoriteAddedAt: String?,
        val watchedAt: String?,
        val watchedDate: String?,
        val rating: Triple<Int, String, String>?
    )

    private data class PersonalSeriesTruth(
        val tmdbId: Long,
        val addedAt: String?,
        val favorite: Boolean,
        val favoriteAddedAt: String?,
        val completedAt: String?,
        val watchedDate: String?,
        val abandoned: Boolean,
        val rating: Triple<Int, String, String>?,
        // Sorted by episode TMDB ID -> watchedAt.
        val watchedEpisodes: List<Pair<Long, String>>
    )

    private data class IndependentPersonalOracle(
        val movies: List<PersonalMovieTruth>,
        val series: List<PersonalSeriesTruth>
    )

    private fun readIndependentPersonalOracle(db: BingeeDatabase): IndependentPersonalOracle {
        val sqlDb = db.openHelper.readableDatabase
        val movies = mutableListOf<PersonalMovieTruth>()
        sqlDb.query(
            """
            SELECT r.external_id, l.added_at, m.is_favorite, m.favorite_added_at,
                   mp.watched_at, mp.watched_date, mr.rating_value, mr.rated_at, mr.updated_at
            FROM media_entries m
            INNER JOIN external_refs r ON r.local_media_id = m.local_media_id AND r.source = 'TMDB'
            LEFT JOIN library_entries l ON l.local_media_id = m.local_media_id
            LEFT JOIN movie_watch_progress mp ON mp.local_media_id = m.local_media_id
            LEFT JOIN media_ratings mr ON mr.local_media_id = m.local_media_id
            WHERE m.media_type = 'MOVIE'
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                val rating = if (!c.isNull(6)) Triple(c.getInt(6), c.getString(7), c.getString(8)) else null
                movies += PersonalMovieTruth(
                    tmdbId = c.getString(0).toLong(),
                    addedAt = if (c.isNull(1)) null else c.getString(1),
                    favorite = c.getInt(2) == 1,
                    favoriteAddedAt = if (c.isNull(3)) null else c.getString(3),
                    watchedAt = if (c.isNull(4)) null else c.getString(4),
                    watchedDate = if (c.isNull(5)) null else c.getString(5),
                    rating = rating
                )
            }
        }

        val series = mutableListOf<PersonalSeriesTruth>()
        sqlDb.query(
            """
            SELECT m.local_media_id, r.external_id, l.added_at, m.is_favorite, m.favorite_added_at,
                   sp.completed_at, sp.watched_date, COALESCE(so.is_abandoned, 0),
                   mr.rating_value, mr.rated_at, mr.updated_at
            FROM media_entries m
            INNER JOIN external_refs r ON r.local_media_id = m.local_media_id AND r.source = 'TMDB'
            LEFT JOIN library_entries l ON l.local_media_id = m.local_media_id
            LEFT JOIN series_watch_progress sp ON sp.local_media_id = m.local_media_id
            LEFT JOIN series_state_overrides so ON so.local_media_id = m.local_media_id
            LEFT JOIN media_ratings mr ON mr.local_media_id = m.local_media_id
            WHERE m.media_type = 'SERIES'
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                val localMediaId = c.getLong(0)
                val episodes = mutableListOf<Pair<Long, String>>()
                sqlDb.query(
                    """
                    SELECT e.external_id, ep.watched_at
                    FROM episode_watch_progress ep
                    INNER JOIN episodes e ON e.local_episode_id = ep.local_episode_id
                    INNER JOIN seasons s ON s.local_season_id = e.local_season_id
                    WHERE s.local_media_id = ?
                    """.trimIndent(),
                    arrayOf<Any>(localMediaId)
                ).use { ec ->
                    while (ec.moveToNext()) {
                        episodes += ec.getString(0).toLong() to ec.getString(1)
                    }
                }
                val rating = if (!c.isNull(8)) Triple(c.getInt(8), c.getString(9), c.getString(10)) else null
                series += PersonalSeriesTruth(
                    tmdbId = c.getString(1).toLong(),
                    addedAt = if (c.isNull(2)) null else c.getString(2),
                    favorite = c.getInt(3) == 1,
                    favoriteAddedAt = if (c.isNull(4)) null else c.getString(4),
                    completedAt = if (c.isNull(5)) null else c.getString(5),
                    watchedDate = if (c.isNull(6)) null else c.getString(6),
                    abandoned = c.getInt(7) == 1,
                    rating = rating,
                    watchedEpisodes = episodes.sortedBy { it.first }
                )
            }
        }
        return IndependentPersonalOracle(
            movies = movies.sortedBy { it.tmdbId },
            series = series.sortedBy { it.tmdbId }
        )
    }

    private data class DecodedV4Contents(
        val movies: List<BackupV4Movie>,
        val series: List<BackupV4SeriesHeader>,
        val episodesBySeries: Map<Long, List<BackupV4WatchedEpisode>>
    )

    private fun decodeAllV4Records(bytes: ByteArray): DecodedV4Contents {
        val movies = mutableListOf<BackupV4Movie>()
        val seriesList = mutableListOf<BackupV4SeriesHeader>()
        val episodesBySeries = linkedMapOf<Long, MutableList<BackupV4WatchedEpisode>>()
        var currentSeriesId = -1L
        val decoded = BackupV4JsonDecoder.decode(
            bytes = bytes,
            today = today,
            now = now,
            visitor = object : BackupV4RecordVisitor {
                override fun onMovie(movie: BackupV4Movie) {
                    movies += movie
                }

                override fun onSeriesHeader(seriesIndex: Int, series: BackupV4SeriesHeader) {
                    seriesList += series
                    currentSeriesId = series.tmdbId
                    episodesBySeries[currentSeriesId] = mutableListOf()
                }

                override fun onWatchedEpisode(seriesIndex: Int, seriesTmdbId: Long, episode: BackupV4WatchedEpisode) {
                    episodesBySeries.getValue(seriesTmdbId) += episode
                }
            }
        )
        assertTrue(decoded is BackupV4DecodeResult.Success)
        return DecodedV4Contents(
            movies = movies.sortedBy { it.tmdbId },
            series = seriesList.sortedBy { it.tmdbId },
            episodesBySeries = episodesBySeries.mapValues { (_, eps) -> eps.sortedBy { it.tmdbId } }
        )
    }
}
