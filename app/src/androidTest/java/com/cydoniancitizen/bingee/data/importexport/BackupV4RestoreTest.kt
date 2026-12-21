package com.cydoniancitizen.bingee.data.importexport

import android.content.Context
import android.database.sqlite.SQLiteFullException
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cydoniancitizen.bingee.core.model.Episode
import com.cydoniancitizen.bingee.core.model.ExternalMediaRef
import com.cydoniancitizen.bingee.core.model.MediaDetails
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.core.model.ProductionStatus
import com.cydoniancitizen.bingee.core.model.Season
import com.cydoniancitizen.bingee.core.model.SeriesTrackingState
import com.cydoniancitizen.bingee.core.result.AppError
import com.cydoniancitizen.bingee.core.result.AppResult
import com.cydoniancitizen.bingee.data.CacheFreshnessPolicy
import com.cydoniancitizen.bingee.data.background.CalendarRefreshWorkerExecutor
import com.cydoniancitizen.bingee.data.background.WorkerRunDecision
import com.cydoniancitizen.bingee.data.calendar.ReleaseEventProjector
import com.cydoniancitizen.bingee.data.calendar.RoomMetadataCalendarStore
import com.cydoniancitizen.bingee.data.details.DefaultMediaDetailsRepository
import com.cydoniancitizen.bingee.data.library.DefaultLibraryRepository
import com.cydoniancitizen.bingee.data.library.local.BingeeDatabase
import com.cydoniancitizen.bingee.data.library.local.EpisodeEntity
import com.cydoniancitizen.bingee.data.library.local.EpisodeWatchProgressEntity
import com.cydoniancitizen.bingee.data.library.local.ExternalRefEntity
import com.cydoniancitizen.bingee.data.library.local.LibraryMembershipEntity
import com.cydoniancitizen.bingee.data.library.local.MediaDetailsEntity
import com.cydoniancitizen.bingee.data.library.local.MediaEntity
import com.cydoniancitizen.bingee.data.library.local.MediaGenreEntity
import com.cydoniancitizen.bingee.data.library.local.MediaRatingEntity
import com.cydoniancitizen.bingee.data.library.local.MovieWatchProgressEntity
import com.cydoniancitizen.bingee.data.library.local.PortablePreferencesEntity
import com.cydoniancitizen.bingee.data.library.local.SeasonEntity
import com.cydoniancitizen.bingee.data.library.local.SeriesStateOverrideEntity
import com.cydoniancitizen.bingee.data.library.local.SeriesWatchProgressEntity
import com.cydoniancitizen.bingee.data.series.DefaultSeriesRepository
import com.cydoniancitizen.bingee.data.settings.AppLanguage
import com.cydoniancitizen.bingee.data.settings.AppTheme
import com.cydoniancitizen.bingee.data.settings.DataStoreReleaseNotificationPreferences
import com.cydoniancitizen.bingee.data.settings.PortableAppearancePreferences
import com.cydoniancitizen.bingee.data.settings.PortableUserPreferencesStore
import com.cydoniancitizen.bingee.data.settings.ProfileDisplayModes
import com.cydoniancitizen.bingee.data.settings.ProfileViewMode
import com.cydoniancitizen.bingee.data.settings.bingeePreferenceData
import com.cydoniancitizen.bingee.data.settings.bingeePreferences
import com.cydoniancitizen.bingee.data.tmdb.details.TmdbDetailsRemoteDataSource
import com.cydoniancitizen.bingee.data.tmdb.details.TmdbMediaDetailsPayload
import com.cydoniancitizen.bingee.data.tmdb.series.TmdbSeasonPayload
import com.cydoniancitizen.bingee.data.tmdb.series.TmdbSeasonRemoteDataSource
import com.cydoniancitizen.bingee.testutil.TestCalendarDateSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Comprehensive Phase 3 instrumented verification for atomic JSON v4 restore, independent
 * Room personal-data equivalence oracle, missing-metadata invariants, settings preservation,
 * legacy v1/v2/v3 compatibility, concurrency/generation guards, and failure recovery.
 */
@RunWith(AndroidJUnit4::class)
class BackupV4RestoreTest {
    private lateinit var context: Context
    private lateinit var database: BingeeDatabase
    private lateinit var restoreGeneration: RestoreGeneration
    private lateinit var store: BackupDataStore
    private lateinit var stagingStore: BackupStagingFileStore

    private val exportedAt = Instant.parse("2026-08-04T10:00:00Z")
    private val today = LocalDate.of(2026, 8, 18)
    private val now = Instant.parse("2026-08-18T12:00:00Z")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, BingeeDatabase::class.java).build()
        restoreGeneration = RestoreGeneration()
        store = BackupDataStore(
            database,
            database.portableSnapshotDao(),
            database.releaseEventDao(),
            DataStoreReleaseNotificationPreferences(context, database, database.portableSnapshotDao()),
            PortableUserPreferencesStore(context, database, database.portableSnapshotDao()),
            restoreGeneration
        )
        stagingStore = BackupStagingFileStore(context)
    }

    @After
    fun tearDown() {
        database.close()
    }

    /**
     * Independent personal-data oracle reading Room tables directly (NOT via v4 codec),
     * normalized strictly by canonical TMDB identity + media type.
     */
    private data class OracleRating(val value: Int, val ratedAt: Instant, val updatedAt: Instant)

    private data class OracleWatchedEpisode(
        val episodeTmdbId: Long,
        val season: Int,
        val episode: Int,
        val watchedAt: Instant
    )

    private data class OracleMovie(
        val tmdbId: Long,
        val title: String,
        val year: Int?,
        val addedAt: Instant?,
        val favorite: Boolean,
        val favoriteAddedAt: Instant?,
        val watchedAt: Instant?,
        val watchedDate: LocalDate?,
        val rating: OracleRating?
    )

    private data class OracleSeries(
        val tmdbId: Long,
        val title: String,
        val year: Int?,
        val addedAt: Instant?,
        val favorite: Boolean,
        val favoriteAddedAt: Instant?,
        val completedAt: Instant?,
        val watchedDate: LocalDate?,
        val abandoned: Boolean,
        val rating: OracleRating?,
        val watchedEpisodes: Set<OracleWatchedEpisode>
    )

    private data class PersonalDatabaseOracle(val movies: Map<Long, OracleMovie>, val series: Map<Long, OracleSeries>)

    private suspend fun readIndependentPersonalOracle(db: BingeeDatabase): PersonalDatabaseOracle {
        val snap = db.portableSnapshotDao().readSnapshot(includeCache = false)
        val refsByMedia = snap.refs.filter { it.source == MediaSource.TMDB }.groupBy { it.localMediaId }
        val membershipsByMedia = snap.memberships.associateBy { it.localMediaId }
        val movieProgressByMedia = snap.movieProgress.associateBy { it.localMediaId }
        val seriesProgressByMedia = snap.seriesProgress.associateBy { it.localMediaId }
        val abandonedMediaIds = snap.seriesStateOverrides.filter { it.isAbandoned }.map { it.localMediaId }.toSet()
        val ratingsByMedia = snap.ratings.associateBy { it.localMediaId }
        val seasonsById = snap.seasons.associateBy { it.localSeasonId }
        val episodesById = snap.episodes.associateBy { it.localEpisodeId }

        val watchedBySeriesId = mutableMapOf<Long, MutableSet<OracleWatchedEpisode>>()
        for (epProg in snap.episodeProgress) {
            val ep = episodesById.getValue(epProg.localEpisodeId)
            val season = seasonsById.getValue(ep.localSeasonId)
            val epTmdbId = checkNotNull(parseCanonicalTmdbIdLongOrNull(ep.externalId))
            watchedBySeriesId.getOrPut(season.localMediaId) { linkedSetOf() }.add(
                OracleWatchedEpisode(
                    episodeTmdbId = epTmdbId,
                    season = season.seasonNumber,
                    episode = ep.episodeNumber,
                    watchedAt = epProg.watchedAt
                )
            )
        }

        val movies = linkedMapOf<Long, OracleMovie>()
        val series = linkedMapOf<Long, OracleSeries>()
        for (media in snap.media) {
            val tmdbId = refsByMedia.getValue(media.localMediaId)
                .single { !it.isAlias }.externalId.toLong()
            val resolvedYear = media.releaseYear ?: media.releaseDate?.year
            val rating = ratingsByMedia[media.localMediaId]?.let {
                OracleRating(it.ratingValue, it.ratedAt, it.updatedAt)
            }
            if (media.mediaType == MediaType.MOVIE) {
                val mp = movieProgressByMedia[media.localMediaId]
                movies[tmdbId] = OracleMovie(
                    tmdbId = tmdbId,
                    title = media.title,
                    year = resolvedYear,
                    addedAt = membershipsByMedia[media.localMediaId]?.addedAt,
                    favorite = media.isFavorite,
                    favoriteAddedAt = media.favoriteAddedAt,
                    watchedAt = mp?.watchedAt,
                    watchedDate = mp?.watchedDate,
                    rating = rating
                )
            } else {
                val sp = seriesProgressByMedia[media.localMediaId]
                series[tmdbId] = OracleSeries(
                    tmdbId = tmdbId,
                    title = media.title,
                    year = resolvedYear,
                    addedAt = membershipsByMedia[media.localMediaId]?.addedAt,
                    favorite = media.isFavorite,
                    favoriteAddedAt = media.favoriteAddedAt,
                    completedAt = sp?.completedAt,
                    watchedDate = sp?.watchedDate,
                    abandoned = media.localMediaId in abandonedMediaIds,
                    rating = rating,
                    watchedEpisodes = watchedBySeriesId[media.localMediaId].orEmpty()
                )
            }
        }
        return PersonalDatabaseOracle(movies, series)
    }

    private suspend fun seedRichDatabase(db: BingeeDatabase) {
        val dao = db.portableSnapshotDao()
        db.withTransaction {
            // Custom app preferences that MUST survive restore untouched.
            dao.replacePreferences(
                PortablePreferencesEntity(
                    notificationLeadDays = 7,
                    notifyMovieReleases = false,
                    notifySeasonPremieres = true,
                    notifyEpisodeAirings = false,
                    legacyBridgeCompleted = true,
                    theme = AppTheme.DARK.name,
                    language = AppLanguage.ITALIAN.name,
                    hideEpisodeSpoilers = true,
                    watchedMoviesDisplayMode = ProfileViewMode.GRID.name,
                    watchedTvSeriesDisplayMode = ProfileViewMode.GRID.name,
                    watchLaterMoviesDisplayMode = ProfileViewMode.LIST.name,
                    watchLaterTvSeriesDisplayMode = ProfileViewMode.GRID.name,
                    favoritesMoviesDisplayMode = ProfileViewMode.GRID.name,
                    favoritesTvSeriesDisplayMode = ProfileViewMode.LIST.name,
                    legacySettingsBridgeCompleted = true
                )
            )

            // 1. In-library movie with TMDB ID 1399 (collides with series 1399), manual date, favorite + nanos, rating.
            val m1 = dao.insertMedia(
                MediaEntity(
                    mediaType = MediaType.MOVIE,
                    title = "Collision Movie 🎬",
                    originalTitle = "Original Title",
                    overview = "Cached TMDB overview",
                    posterUrl = "https://image.tmdb.org/t/p/w342/poster.jpg",
                    releaseDate = LocalDate.of(2025, 3, 14),
                    createdAt = exportedAt,
                    metadataUpdatedAt = exportedAt,
                    isFavorite = true,
                    favoriteAddedAt = Instant.parse("2026-02-01T10:11:12.123456789Z"),
                    runtimeMinutes = 124
                )
            )
            dao.insertExternalRef(ExternalRefEntity(m1, MediaSource.TMDB, MediaType.MOVIE, "1399"))
            dao.insertMembership(LibraryMembershipEntity(m1, Instant.parse("2026-01-01T00:00:00Z")))
            dao.insertMovieProgress(
                MovieWatchProgressEntity(m1, Instant.parse("2026-03-01T20:00:00.500Z"), LocalDate.of(2026, 2, 28))
            )
            dao.insertRating(
                MediaRatingEntity(
                    m1,
                    9,
                    Instant.parse("2026-03-02T00:00:00Z"),
                    Instant.parse("2026-04-02T00:00:00Z")
                )
            )
            dao.insertGenres(listOf(MediaGenreEntity(m1, 0, "Drama", MediaSource.TMDB, 18L)))
            db.detailsDao().storeDetails(
                candidate = MediaEntity(
                    localMediaId = m1,
                    mediaType = MediaType.MOVIE,
                    title = "Collision Movie 🎬",
                    originalTitle = "Original Title",
                    overview = "Cached TMDB overview",
                    posterUrl = "https://image.tmdb.org/t/p/w342/poster.jpg",
                    releaseDate = LocalDate.of(2025, 3, 14),
                    createdAt = exportedAt,
                    metadataUpdatedAt = exportedAt,
                    isFavorite = true,
                    favoriteAddedAt = Instant.parse("2026-02-01T10:11:12.123456789Z"),
                    runtimeMinutes = 124
                ),
                source = MediaSource.TMDB,
                externalId = "1399",
                details = MediaDetailsEntity(
                    localMediaId = m1,
                    backdropUrl = null,
                    productionStatus = "RELEASED",
                    originalLanguage = "en",
                    runtimeMinutes = 124,
                    episodeRuntimeMinutes = null,
                    numberOfSeasons = null,
                    numberOfEpisodes = null,
                    detailsFetchedAt = exportedAt
                ),
                genres = listOf(MediaGenreEntity(m1, 0, "Drama", MediaSource.TMDB, 18L))
            )

            // 2. Out-of-library legacy favorite movie (no favoriteAddedAt, no year, rated only).
            val m2 = dao.insertMedia(
                MediaEntity(
                    mediaType = MediaType.MOVIE,
                    title = "Out Of Library Favorite",
                    originalTitle = null,
                    overview = null,
                    posterUrl = null,
                    releaseDate = null,
                    releaseYear = null,
                    createdAt = exportedAt,
                    metadataUpdatedAt = exportedAt,
                    isFavorite = true,
                    favoriteAddedAt = null
                )
            )
            dao.insertExternalRef(ExternalRefEntity(m2, MediaSource.TMDB, MediaType.MOVIE, "600"))
            dao.insertRating(
                MediaRatingEntity(
                    m2,
                    7,
                    Instant.parse("2026-02-05T03:04:05Z"),
                    Instant.parse("2026-02-05T03:04:05Z")
                )
            )

            // 3. Cache-only movie (must NOT survive v4 export/restore).
            val cacheMovie = dao.insertMedia(
                MediaEntity(
                    mediaType = MediaType.MOVIE,
                    title = "Cache Only Movie",
                    originalTitle = null,
                    overview = null,
                    posterUrl = null,
                    releaseDate = LocalDate.of(2027, 1, 1),
                    createdAt = exportedAt,
                    metadataUpdatedAt = exportedAt
                )
            )
            dao.insertExternalRef(ExternalRefEntity(cacheMovie, MediaSource.TMDB, MediaType.MOVIE, "9999"))

            // 4. Series with SAME TMDB ID 1399, abandoned, explicitly completed with manual date,
            //    season 0 special watched + season 1 ep 1 watched + unwatched ep 2 (must NOT be restored).
            val s1 = dao.insertMedia(
                MediaEntity(
                    mediaType = MediaType.SERIES,
                    title = "Collision Series Ω",
                    originalTitle = "Original Series",
                    overview = "Cached series overview",
                    posterUrl = "https://image.tmdb.org/t/p/w342/series.jpg",
                    releaseDate = LocalDate.of(2024, 5, 10),
                    createdAt = exportedAt,
                    metadataUpdatedAt = exportedAt,
                    isFavorite = false
                )
            )
            dao.insertExternalRef(ExternalRefEntity(s1, MediaSource.TMDB, MediaType.SERIES, "1399"))
            dao.insertMembership(LibraryMembershipEntity(s1, Instant.parse("2026-01-05T00:00:00Z")))
            dao.insertSeriesProgress(
                SeriesWatchProgressEntity(
                    s1,
                    watchedDate = LocalDate.of(2026, 7, 15),
                    completedAt = Instant.parse("2026-07-16T08:00:00Z")
                )
            )
            dao.insertSeriesStateOverride(SeriesStateOverrideEntity(s1, isAbandoned = true))
            dao.insertRating(
                MediaRatingEntity(
                    s1,
                    8,
                    Instant.parse("2026-05-01T00:00:00Z"),
                    Instant.parse("2026-05-01T00:00:00Z")
                )
            )
            val season0 = dao.insertSeason(
                SeasonEntity(
                    localMediaId = s1,
                    source = MediaSource.TMDB,
                    externalId = "s13990",
                    seasonNumber = 0,
                    name = "Specials",
                    overview = "Special overview",
                    posterUrl = null,
                    airDate = LocalDate.of(2024, 5, 1),
                    episodeCount = 2,
                    metadataUpdatedAt = exportedAt,
                    episodesFetchedAt = exportedAt
                )
            )
            val ep0 = dao.insertEpisode(
                EpisodeEntity(
                    localSeasonId = season0,
                    source = MediaSource.TMDB,
                    externalId = "20001",
                    episodeNumber = 1,
                    title = "Special Episode",
                    overview = "Overview",
                    airDate = LocalDate.of(2024, 5, 1),
                    runtimeMinutes = 52,
                    stillUrl = null,
                    metadataUpdatedAt = exportedAt
                )
            )
            dao.insertEpisodeProgress(
                EpisodeWatchProgressEntity(ep0, Instant.parse("2026-06-01T10:00:00.000000001Z"))
            )
            // Unwatched episode on season 0 — MUST NOT be exported or restored by v4!
            dao.insertEpisode(
                EpisodeEntity(
                    localSeasonId = season0,
                    source = MediaSource.TMDB,
                    externalId = "20002",
                    episodeNumber = 2,
                    title = "Unwatched Special",
                    overview = null,
                    airDate = LocalDate.of(2026, 12, 31),
                    runtimeMinutes = 30,
                    stillUrl = null,
                    metadataUpdatedAt = exportedAt
                )
            )

            // 5. Out-of-library series with ONLY a watched episode (season 2 ep 5).
            val s2 = dao.insertMedia(
                MediaEntity(
                    mediaType = MediaType.SERIES,
                    title = "Out Of Library Watched Series",
                    originalTitle = null,
                    overview = null,
                    posterUrl = null,
                    releaseDate = null,
                    releaseYear = 2019,
                    createdAt = exportedAt,
                    metadataUpdatedAt = exportedAt
                )
            )
            dao.insertExternalRef(ExternalRefEntity(s2, MediaSource.TMDB, MediaType.SERIES, "202"))
            val season2 = dao.insertSeason(
                SeasonEntity(
                    localMediaId = s2,
                    source = MediaSource.TMDB,
                    externalId = "s2022",
                    seasonNumber = 2,
                    name = "Season 2",
                    overview = null,
                    posterUrl = null,
                    airDate = null,
                    episodeCount = 10,
                    metadataUpdatedAt = exportedAt,
                    episodesFetchedAt = exportedAt
                )
            )
            val ep2 = dao.insertEpisode(
                EpisodeEntity(
                    localSeasonId = season2,
                    source = MediaSource.TMDB,
                    externalId = "30005",
                    episodeNumber = 5,
                    title = "Episode 5",
                    overview = null,
                    airDate = LocalDate.of(2019, 10, 5),
                    runtimeMinutes = 45,
                    stillUrl = null,
                    metadataUpdatedAt = exportedAt
                )
            )
            dao.insertEpisodeProgress(EpisodeWatchProgressEntity(ep2, Instant.parse("2026-06-02T11:00:00Z")))

            // Backfill release events before export so we also prove v4 restore clears them and creates zero events.
            db.releaseEventDao().backfill(exportedAt)
        }
    }

    @Test
    fun v4ExportRestoreIndependentOracleMissingMetadataSettingsPreservationAndOfflineReexport() = runBlocking {
        seedRichDatabase(database)
        val expectedOracle = readIndependentPersonalOracle(database)
        val originalPrefs = checkNotNull(database.portableSnapshotDao().getPreferences())
        val originalIds = database.portableSnapshotDao().readSnapshot().media.map { it.localMediaId }.toSet()

        // Also seed DataStore font scale & TMDB credential file in noBackupFilesDir to verify preservation.
        val fontKey = floatPreferencesKey("test_phase3_font_scale_probe")
        val priorDataStore = context.bingeePreferenceData.first()
        val credentialProbe = File(context.noBackupFilesDir, "tmdb_credential_phase3_probe.bin")
        credentialProbe.writeText("secret-token-probe")
        val exportFile = File(context.cacheDir, "v4-full-roundtrip-export.json")
        var staged: StagedBackupFile? = null
        try {
            context.bingeePreferences.edit { it[fontKey] = 1.35f }

            // 1. Export v4 offline.
            val exportedPreview = store.exportV4ToFile(exportedAt, exportFile)
            val firstExportBytes = exportFile.readBytes()

            // 2. Acquire via streaming staging store.
            val acquireResult = stagingStore.acquireFromStream({ exportFile.inputStream() })
            assertTrue(acquireResult is BackupAcquireResult.Success)
            staged = (acquireResult as BackupAcquireResult.Success).staged

            // Staging file lives in noBackupFilesDir and MUST be rejected by FileProvider!
            assertTrue(staged.file.absolutePath.startsWith(context.noBackupFilesDir.absolutePath))
            var fileProviderRejected = false
            try {
                FileProvider.getUriForFile(context, "${context.packageName}.backup-files", staged.file)
            } catch (_: IllegalArgumentException) {
                fileProviderRejected = true
            }
            assertTrue("FileProvider must never expose restore staging files", fileProviderRejected)

            // 3. Validate via unified dispatcher (no DB writes yet).
            val inspected = BackupArchiveInspector.inspect(staged.file, today, now, store.currentLibraryCount())
            assertTrue(inspected is BackupInspectResult.V4)
            val preview = (inspected as BackupInspectResult.V4).preview
            assertEquals(exportedPreview.movieCount, preview.movieCount)
            assertEquals(exportedPreview.seriesCount, preview.seriesCount)
            assertEquals(exportedPreview.libraryCount, preview.libraryCount)
            assertEquals(exportedPreview.favoriteCount, preview.favoriteCount)
            assertEquals(exportedPreview.watchedMovieCount, preview.watchedMovieCount)
            assertEquals(exportedPreview.completedSeriesCount, preview.completedSeriesCount)
            assertEquals(exportedPreview.abandonedSeriesCount, preview.abandonedSeriesCount)
            assertEquals(exportedPreview.watchedEpisodeCount, preview.watchedEpisodeCount)
            assertEquals(exportedPreview.ratingCount, preview.ratingCount)
            assertEquals(4, preview.mediaCount) // 2 movies + 2 series
            assertEquals(2, preview.libraryCount) // only 2 in library (2 are out-of-library!)

            // 4. Atomic restore v4 into the same Room database.
            val localState = store.capturePersonalStateSnapshot()
            store.restoreV4(staged, preview, expectedLocalState = localState)

            // 5. Verify independent personal-data oracle directly on Room!
            val restoredOracle = readIndependentPersonalOracle(database)
            assertEquals(expectedOracle, restoredOracle)

            // 6. Verify Room IDs regenerated and cache/missing-metadata Room v11 invariants!
            val snap = database.portableSnapshotDao().readSnapshot()
            assertEquals(4, snap.media.size) // Cache-only movie 9999 was NOT restored.
            assertTrue(snap.media.none { it.localMediaId in originalIds }) // Regenerated auto-IDs!
            assertTrue(snap.media.all { it.releaseDate == null }) // Never fabricate full dates!
            assertEquals(
                mapOf("1399" to 2025, "600" to null),
                snap.media.filter { it.mediaType == MediaType.MOVIE }.associate { m ->
                    snap.refs.single { it.localMediaId == m.localMediaId }.externalId to m.releaseYear
                }
            )
            assertEquals(
                mapOf("1399" to 2024, "202" to 2019),
                snap.media.filter { it.mediaType == MediaType.SERIES }.associate { s ->
                    snap.refs.single { it.localMediaId == s.localMediaId }.externalId to s.releaseYear
                }
            )
            assertTrue(snap.genres.isEmpty())
            assertTrue(
                snap.seasons.all {
                    it.externalId == null && it.episodeCount == 0 && it.episodesFetchedAt == null
                }
            )
            assertEquals(2, snap.episodes.size) // ONLY watched episodes restored (unwatched 20002 excluded!)
            assertTrue(
                snap.episodes.all {
                    it.title == null && it.overview == null && it.airDate == null &&
                        it.runtimeMinutes == null && it.stillUrl == null
                }
            )
            // Zero release events generated from missing metadata!
            assertTrue(
                database.releaseEventDao().observeActiveEvents(LocalDate.of(1900, 1, 1), null).first().isEmpty()
            )
            // Explicit series completion MUST be preserved independently of missing metadata!
            val libRepo = DefaultLibraryRepository(
                database.libraryDao(),
                database.watchProgressDao(),
                database.ratingDao(),
                Clock.fixed(now, ZoneOffset.UTC),
                TestCalendarDateSource(today),
                Dispatchers.Default,
                database,
                restoreGeneration
            )
            val entries = (libRepo.observeEntries().first() as AppResult.Success).value
            val restoredSeries1399 = entries.single {
                it.mediaType == MediaType.SERIES &&
                    it.mediaRef.externalId == "1399"
            }
            assertEquals(SeriesTrackingState.ABANDONED, restoredSeries1399.serialState)
            assertEquals(Instant.parse("2026-07-16T08:00:00Z"), restoredSeries1399.seriesCompletedAt)
            val viewing = (libRepo.observePersonalViewing().first() as AppResult.Success).value
            val viewing1399 = viewing.single {
                it.mediaType == MediaType.SERIES && it.mediaRef.externalId == "1399"
            }
            assertEquals(true, viewing1399.seriesIsCurrentlyComplete)
            assertEquals(Instant.parse("2026-07-16T08:00:00Z"), viewing1399.seriesCompletedAt)
            assertEquals(LocalDate.of(2026, 7, 15), viewing1399.watchedDate)
            // Un-abandoning the restored series immediately exposes WATCHED / isCompletedTitle even offline with missing metadata.
            assertTrue(
                libRepo.setSeriesAbandoned(
                    ExternalMediaRef(MediaSource.TMDB, "1399"),
                    isAbandoned = false
                ) is AppResult.Success
            )
            val unAbandonedEntry = withTimeout(5_000L) {
                libRepo.observeEntries().first { res ->
                    val list = (res as? AppResult.Success)?.value ?: return@first false
                    list.single { it.mediaType == MediaType.SERIES && it.mediaRef.externalId == "1399" }
                        .serialState == SeriesTrackingState.WATCHED
                }
            }
            assertTrue(unAbandonedEntry is AppResult.Success)
            val unAbandonedViewing = withTimeout(5_000L) {
                libRepo.observePersonalViewing().first { res ->
                    val list = (res as? AppResult.Success)?.value ?: return@first false
                    list.single { it.mediaType == MediaType.SERIES && it.mediaRef.externalId == "1399" }
                        .isCompletedTitle
                }
            }
            assertTrue(unAbandonedViewing is AppResult.Success)
            // Restore abandoned flag so the subsequent re-export byte-for-byte parity check matches original DB.
            assertTrue(
                libRepo.setSeriesAbandoned(
                    ExternalMediaRef(MediaSource.TMDB, "1399"),
                    isAbandoned = true
                ) is AppResult.Success
            )

            // 7. Verify ALL app settings, DataStore, and TMDB credential file preserved untouched!
            assertEquals(originalPrefs, database.portableSnapshotDao().getPreferences())
            assertEquals(1.35f, context.bingeePreferenceData.first()[fontKey])
            assertEquals("secret-token-probe", credentialProbe.readText())

            // 8. Immediate offline re-export produces byte-identical JSON v4!
            val reexportStream = ByteArrayOutputStream()
            store.exportV4ToStream(exportedAt, reexportStream)
            assertArrayEquals(firstExportBytes, reexportStream.toByteArray())
        } finally {
            staged?.delete()
            exportFile.delete()
            credentialProbe.delete()
            context.bingeePreferences.edit {
                if (priorDataStore[fontKey] == null) it.remove(fontKey) else it[fontKey] = priorDataStore[fontKey]!!
            }
        }
    }

    @Test
    fun diskRestoreWithExternalProcessInterruption() = runBlocking {
        val args = androidx.test.platform.app.InstrumentationRegistry.getArguments()
        val stop = args.getString("interruptBackupAt")
        val verify = args.getString("verifyBackupAfter")
        val name = "bingee-interruption-test.db"
        if (verify == null) context.deleteDatabase(name)
        fun checkpoint(stage: String) {
            if (stop == stage) {
                android.util.Log.i("BINGEE_INTERRUPT", stage)
                Thread.sleep(60_000)
                error("External interrupt did not arrive")
            }
        }
        seedRichDatabase(database)
        val before = readIndependentPersonalOracle(database)
        database.openHelper.writableDatabase.execSQL("UPDATE media_ratings SET rating_value = 11 - rating_value")
        val expected = readIndependentPersonalOracle(database)
        assertTrue(before != expected)
        val disk = Room.databaseBuilder(context, BingeeDatabase::class.java, name).build()
        try {
            val dao = disk.portableSnapshotDao()
            val target = BackupDataStore(
                disk,
                dao,
                disk.releaseEventDao(),
                DataStoreReleaseNotificationPreferences(context, disk, dao),
                PortableUserPreferencesStore(context, disk, dao),
                RestoreGeneration()
            )
            if (verify != null) {
                assertEquals(if (verify == "COMMITTED") expected else before, readIndependentPersonalOracle(disk))
            } else {
                seedRichDatabase(disk)
                val file = File(context.cacheDir, "interrupt.json")
                val preview = store.exportV4ToFile(exportedAt, file)
                val acquired = stagingStore.acquireFromStream({
                    object : java.io.FilterInputStream(file.inputStream()) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            checkpoint("ACQUIRE")
                            return super.read(b, off, len)
                        }
                    }
                }) as BackupAcquireResult.Success
                try {
                    java.io.FileInputStream(acquired.staged.file).use { stream ->
                        val input = object : java.io.FilterInputStream(stream) {
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                checkpoint("VALIDATE")
                                return super.read(b, off, len)
                            }
                        }
                        assertTrue(BackupV4JsonDecoder.decode(input, today, now) is BackupV4DecodeResult.Success)
                    }
                    checkpoint("PREVIEW")
                    target.restoreV4(acquired.staged, preview) { checkpoint(it.name) }
                    checkpoint("COMMITTED")
                    assertEquals(expected, readIndependentPersonalOracle(disk))
                } finally {
                    acquired.staged.delete()
                    file.delete()
                }
            }
        } finally {
            disk.close()
            context.deleteDatabase(name)
        }
        Unit
    }

    @Test
    fun restorePersistsAcrossDatabaseCloseAndReopenSimulatingProcessRestart() = runBlocking {
        val dbName = "bingee-phase3-restart-test.db"
        context.deleteDatabase(dbName)
        var diskDb: BingeeDatabase? = null
        var reopenedDb: BingeeDatabase? = null
        val exportFile = File(context.cacheDir, "v4-restart-export.json")
        var staged: StagedBackupFile? = null
        try {
            diskDb = Room.databaseBuilder(context, BingeeDatabase::class.java, dbName).build()
            val diskStore = BackupDataStore(
                diskDb,
                diskDb.portableSnapshotDao(),
                diskDb.releaseEventDao(),
                DataStoreReleaseNotificationPreferences(context, diskDb, diskDb.portableSnapshotDao()),
                PortableUserPreferencesStore(context, diskDb, diskDb.portableSnapshotDao()),
                RestoreGeneration()
            )
            seedRichDatabase(diskDb)
            val expectedOracle = readIndependentPersonalOracle(diskDb)
            val expectedPrefs = checkNotNull(diskDb.portableSnapshotDao().getPreferences())

            val preview = diskStore.exportV4ToFile(exportedAt, exportFile)
            staged =
                (stagingStore.acquireFromStream({ exportFile.inputStream() }) as BackupAcquireResult.Success).staged
            diskStore.restoreV4(staged, preview)
            diskDb.close()
            diskDb = null

            // Simulate full process restart with a brand new Room instance against the same SQLite DB file.
            reopenedDb = Room.databaseBuilder(context, BingeeDatabase::class.java, dbName).build()
            assertEquals(expectedOracle, readIndependentPersonalOracle(reopenedDb))
            assertEquals(expectedPrefs, reopenedDb.portableSnapshotDao().getPreferences())
        } finally {
            staged?.delete()
            exportFile.delete()
            diskDb?.close()
            reopenedDb?.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun legacyV1V2V3RestoreValidatesAndIgnoresPreferencesKeepsMetadataAndExportsCleanlyToV4() = runBlocking {
        // Seed distinctive current app settings that MUST NOT be overwritten by legacy v1/v2/v3 backups!
        val currentPrefs = PortablePreferencesEntity(
            notificationLeadDays = 7,
            notifyMovieReleases = false,
            notifySeasonPremieres = false,
            notifyEpisodeAirings = true,
            legacyBridgeCompleted = true,
            theme = AppTheme.DARK.name,
            language = AppLanguage.ITALIAN.name,
            hideEpisodeSpoilers = true,
            watchedMoviesDisplayMode = ProfileViewMode.GRID.name,
            watchedTvSeriesDisplayMode = ProfileViewMode.LIST.name,
            watchLaterMoviesDisplayMode = ProfileViewMode.GRID.name,
            watchLaterTvSeriesDisplayMode = ProfileViewMode.GRID.name,
            favoritesMoviesDisplayMode = ProfileViewMode.LIST.name,
            favoritesTvSeriesDisplayMode = ProfileViewMode.GRID.name,
            legacySettingsBridgeCompleted = true
        )
        database.portableSnapshotDao().replacePreferences(currentPrefs)

        val movieRef = BackupRef(MediaSource.TMDB, "550")
        val seriesRef = BackupRef(MediaSource.TMDB, "1399")
        val seasonRef = BackupRef(MediaSource.TMDB, "10001")
        val epRef = BackupRef(MediaSource.TMDB, "20001")
        val legacyDoc = BackupDocument(
            formatId = BACKUP_FORMAT_ID,
            schemaVersion = BACKUP_SCHEMA_VERSION,
            exportedAt = exportedAt,
            data = BackupData(
                media = listOf(
                    BackupMedia(
                        primaryRef = movieRef,
                        externalRefs = listOf(movieRef),
                        mediaType = MediaType.MOVIE,
                        title = "Legacy Movie",
                        originalTitle = "Original Legacy",
                        overview = "Preserved legacy overview",
                        posterUrl = "https://image.tmdb.org/t/p/w342/legacy.jpg",
                        releaseDate = LocalDate.of(1999, 10, 15),
                        isFavorite = true,
                        favoriteAddedAt = Instant.parse("2026-01-01T00:00:00Z"),
                        runtimeMinutes = 139
                    ),
                    BackupMedia(
                        primaryRef = seriesRef,
                        externalRefs = listOf(seriesRef),
                        mediaType = MediaType.SERIES,
                        title = "Legacy Series",
                        originalTitle = null,
                        overview = "Preserved series overview",
                        posterUrl = null,
                        releaseDate = LocalDate.of(2011, 4, 17),
                        isFavorite = false
                    )
                ),
                seasons = listOf(
                    BackupSeason(seriesRef, seasonRef, 0, "Specials", null, null, LocalDate.of(2011, 4, 1), 1)
                ),
                episodes = listOf(
                    BackupEpisode(seasonRef, epRef, 1, "Legacy Special Title", null, LocalDate.of(2011, 4, 1), 50, null)
                ),
                library = listOf(
                    BackupLibraryEntry(movieRef, Instant.parse("2026-01-02T00:00:00Z"), MediaType.MOVIE),
                    BackupLibraryEntry(seriesRef, Instant.parse("2026-01-03T00:00:00Z"), MediaType.SERIES)
                ),
                movieProgress = listOf(
                    BackupMovieProgress(movieRef, Instant.parse("2026-02-01T00:00:00Z"), LocalDate.of(2026, 1, 31))
                ),
                seriesProgress = listOf(
                    BackupSeriesProgress(seriesRef, Instant.parse("2026-03-01T00:00:00Z"), LocalDate.of(2026, 2, 28))
                ),
                abandonedSeries = listOf(BackupAbandonedSeries(seriesRef)),
                episodeProgress = listOf(BackupEpisodeProgress(epRef, Instant.parse("2026-02-15T00:00:00Z"))),
                ratings = listOf(
                    BackupRating(
                        movieRef,
                        10,
                        Instant.parse("2026-02-02T00:00:00Z"),
                        Instant.parse("2026-02-03T00:00:00Z"),
                        MediaType.MOVIE
                    )
                ),
                // Different preferences from currentPrefs — MUST be validated, MUST NOT be applied!
                preferences = BackupPreferences(
                    notificationLeadDays = 0,
                    notifyMovieReleases = true,
                    notifySeasonPremieres = true,
                    notifyEpisodeAirings = false,
                    theme = AppTheme.LIGHT,
                    language = AppLanguage.ENGLISH,
                    hideEpisodeSpoilers = false,
                    profileDisplayModes = ProfileDisplayModes()
                )
            )
        )

        val withAlias = legacyDoc.copy(
            data = legacyDoc.data.copy(
                media = legacyDoc.data.media.map {
                    if (it.primaryRef == movieRef) {
                        it.copy(externalRefs = listOf(BackupRef(MediaSource.TMDB, "42"), movieRef))
                    } else if (it.primaryRef == seriesRef) {
                        it.copy(externalRefs = listOf(seriesRef, BackupRef(MediaSource.TMDB, "42")))
                    } else {
                        it
                    }
                }
            )
        )
        val aliasPlan = BackupArchiveInspector.inspect(BackupJsonCodec.encode(withAlias).inputStream(), today, now, 0)
        store.restore((aliasPlan as BackupInspectResult.Legacy).plan)
        val aliasFile = File(context.cacheDir, "ambiguous-legacy.json")
        try {
            val expected = readIndependentPersonalOracle(database)
            val preview = store.exportV4ToFile(exportedAt, aliasFile)
            val original = aliasFile.readText()
            val json = com.google.gson.JsonParser.parseString(original).asJsonObject
            for ((key, primary) in mapOf("movies" to 550L, "series" to 1399L)) {
                val item = json.getAsJsonArray(key).single().asJsonObject
                assertEquals(primary, item["tmdbId"].asLong)
                assertEquals(42L, item.getAsJsonArray("tmdbAliases").single().asLong)
            }
            val staged = (
                stagingStore.acquireFromStream({
                    aliasFile.inputStream()
                }) as BackupAcquireResult.Success
                ).staged
            try {
                store.restoreV4(staged, preview)
            } finally {
                staged.delete()
            }
            val dao = database.libraryDao()
            for ((type, primary) in mapOf(MediaType.MOVIE to "550", MediaType.SERIES to "1399")) {
                val item = checkNotNull(dao.observeLibraryItem(MediaSource.TMDB, type, primary).first())
                assertEquals(item, dao.observeLibraryItem(MediaSource.TMDB, type, "42").first())
            }
            assertEquals(
                listOf("1399", "550"),
                dao.claimMetadataBackfillCandidates(10, now).map {
                    it.externalId
                }.sorted()
            )
            assertEquals(expected, readIndependentPersonalOracle(database))
            store.exportV4ToFile(exportedAt, aliasFile)
            assertEquals(original, aliasFile.readText())
        } finally {
            aliasFile.delete()
        }

        // Invalid legacy preferences (e.g., leadDays = 99) MUST still be rejected!
        val invalidPrefsDoc = legacyDoc.copy(
            data = legacyDoc.data.copy(preferences = legacyDoc.data.preferences.copy(notificationLeadDays = 99))
        )
        assertTrue(BackupValidator.validate(invalidPrefsDoc, today, now) is BackupValidationResult.Failure)

        for (version in listOf(BACKUP_SCHEMA_VERSION_V1, BACKUP_SCHEMA_VERSION_V2, BACKUP_SCHEMA_VERSION)) {
            val encoded = BackupJsonCodec.encode(
                legacyDoc.copy(
                    schemaVersion = version,
                    data = if (version == BACKUP_SCHEMA_VERSION_V1) {
                        legacyDoc.data.copy(
                            library = legacyDoc.data.library.map { it.copy(mediaType = null) },
                            ratings = legacyDoc.data.ratings.map { it.copy(mediaType = null) }
                        )
                    } else {
                        legacyDoc.data
                    }
                )
            )
            val inspected = BackupArchiveInspector.inspect(encoded.inputStream(), today, now, 0)
            assertTrue("v$version must route to Legacy", inspected is BackupInspectResult.Legacy)
            val legacyResult = inspected as BackupInspectResult.Legacy
            assertEquals(1, legacyResult.preview.favoriteCount)
            assertEquals(1, legacyResult.preview.completedSeriesCount)
            assertEquals(1, legacyResult.preview.abandonedSeriesCount)

            store.restore(legacyResult.plan)

            // 1. Current app settings preserved!
            assertEquals(currentPrefs, database.portableSnapshotDao().getPreferences())
            // 2. Legacy metadata preserved!
            val snap = database.portableSnapshotDao().readSnapshot()
            assertEquals("Preserved legacy overview", snap.media.single { it.mediaType == MediaType.MOVIE }.overview)
            assertEquals("Legacy Special Title", snap.episodes.single().title)

            // 3. Export restored legacy DB to v4 and verify zero personal data loss!
            val oracleAfterLegacy = readIndependentPersonalOracle(database)
            val v4File = File(context.cacheDir, "legacy-v$version-to-v4.json")
            var stagedV4: StagedBackupFile? = null
            try {
                val v4Preview = store.exportV4ToFile(exportedAt, v4File)
                stagedV4 =
                    (stagingStore.acquireFromStream({ v4File.inputStream() }) as BackupAcquireResult.Success).staged
                store.restoreV4(stagedV4, v4Preview)
                assertEquals(oracleAfterLegacy, readIndependentPersonalOracle(database))
                assertEquals(currentPrefs, database.portableSnapshotDao().getPreferences())
            } finally {
                stagedV4?.delete()
                v4File.delete()
            }
        }
    }

    @Test
    fun arbitraryPropertyOrderingAndHeavySingleSeriesRestoreAtomically() = runBlocking {
        // Construct a v4 file with:
        // - >80 KiB leading movies before schemaVersion
        // - a single series with 20,000 watched episodes where watchedEpisodes comes BEFORE tmdbId & title!
        val episodeCount = 20_000
        val file = File(context.cacheDir, "v4-heavy-reordered-restore.json")
        var staged: StagedBackupFile? = null
        try {
            file.bufferedWriter(Charsets.UTF_8).use { w ->
                w.write("""{"movies":[""")
                for (m in 1..1_200) {
                    if (m > 1) w.write(",")
                    w.write(
                        """{"title":"Leading Movie $m with extra padding","tmdbId":$m,"addedAt":"2026-01-01T00:00:00Z"}"""
                    )
                }
                w.write("""],"series":[{"watchedEpisodes":[""")
                for (e in 1..episodeCount) {
                    if (e > 1) w.write(",")
                    val season = (e - 1) / 100 + 1
                    val epNum = (e - 1) % 100 + 1
                    w.write(
                        """{"watchedAt":"2026-03-01T12:00:00Z","episode":$epNum,"season":$season,"tmdbId":${500_000 + e}}"""
                    )
                }
                w.write(
                    """],"year":2005,"addedAt":"2026-01-02T00:00:00Z","title":"20k Episode Series","tmdbId":4242}],"exportedAt":"2026-08-04T10:00:00Z","formatId":"bingee-backup","schemaVersion":4}"""
                )
            }
            assertTrue(file.length() > 1_000_000L)
            staged = (stagingStore.acquireFromStream({ file.inputStream() }) as BackupAcquireResult.Success).staged
            val inspected = BackupArchiveInspector.inspect(staged.file, today, now, 0) as BackupInspectResult.V4
            assertEquals(1_200, inspected.preview.movieCount)
            assertEquals(1, inspected.preview.seriesCount)
            assertEquals(episodeCount, inspected.preview.watchedEpisodeCount)

            store.restoreV4(staged, inspected.preview)

            val snap = database.portableSnapshotDao().readSnapshot()
            assertEquals(1_201, snap.media.size)
            assertEquals(200, snap.seasons.size) // 20,000 / 100 seasons
            assertEquals(episodeCount, snap.episodes.size)
            assertEquals(episodeCount, snap.episodeProgress.size)
        } finally {
            staged?.delete()
            file.delete()
        }
    }

    @Test
    fun v4RestoreRollsBackAtomicallyAtEveryStageAndOnCancellationTamperingOrDiskFull() = runBlocking {
        seedRichDatabase(database)
        val before = database.portableSnapshotDao().readSnapshot()
        val exportFile = File(context.cacheDir, "v4-rollback-source.json")
        var staged: StagedBackupFile? = null
        try {
            val preview = store.exportV4ToFile(exportedAt, exportFile)
            staged =
                (stagingStore.acquireFromStream({ exportFile.inputStream() }) as BackupAcquireResult.Success).staged

            // 1. Rollback at every RestoreStage applicable to v4 (including DELETE_EXISTING).
            val v4Stages = listOf(
                RestoreStage.DELETE_EXISTING,
                RestoreStage.MEDIA,
                RestoreStage.EXTERNAL_REFERENCES,
                RestoreStage.LIBRARY_MEMBERSHIP,
                RestoreStage.MOVIE_PROGRESS,
                RestoreStage.SERIES_PROGRESS,
                RestoreStage.SERIES_STATE,
                RestoreStage.RATINGS,
                RestoreStage.SEASONS,
                RestoreStage.EPISODES,
                RestoreStage.EPISODE_PROGRESS,
                RestoreStage.RELEASE_EVENTS
            )
            for (failedStage in v4Stages) {
                var threw = false
                try {
                    store.restoreV4(
                        stagedFile = staged,
                        preview = preview,
                        failureInjector = RestoreFailureInjector { stage ->
                            if (stage == failedStage) throw RuntimeException("Injected failure at $stage")
                        }
                    )
                } catch (_: RuntimeException) {
                    threw = true
                }
                assertTrue("Expected failure at $failedStage", threw)
                assertEquals(
                    "DB must roll back completely at $failedStage",
                    before,
                    database.portableSnapshotDao().readSnapshot()
                )
            }

            // 2. SQLiteFullException maps to BackupFailureKind.INSUFFICIENT_STORAGE and rolls back!
            var diskFullKind: BackupFailureKind? = null
            try {
                store.restoreV4(
                    stagedFile = staged,
                    preview = preview,
                    failureInjector = RestoreFailureInjector { stage ->
                        if (stage == RestoreStage.EPISODES) throw SQLiteFullException("database or disk is full")
                    }
                )
            } catch (ex: BackupRestoreFailure) {
                diskFullKind = ex.kind
            }
            assertEquals(BackupFailureKind.INSUFFICIENT_STORAGE, diskFullKind)
            assertEquals(before, database.portableSnapshotDao().readSnapshot())

            // 3. Cancellation mid-transaction rolls back completely!
            val enteredDelete = CountDownLatch(1)
            val allowContinue = CountDownLatch(1)
            val job = launch(Dispatchers.IO) {
                store.restoreV4(
                    stagedFile = staged,
                    preview = preview,
                    failureInjector = RestoreFailureInjector { stage ->
                        if (stage == RestoreStage.DELETE_EXISTING) {
                            enteredDelete.countDown()
                            allowContinue.await(5, TimeUnit.SECONDS)
                            throw CancellationException("Cancelled during restore")
                        }
                    }
                )
            }
            assertTrue(enteredDelete.await(5, TimeUnit.SECONDS))
            allowContinue.countDown()
            job.cancelAndJoin()
            assertEquals(before, database.portableSnapshotDao().readSnapshot())

            // 4. Tampered staged file fails with INTEGRITY_MISMATCH and leaves DB intact!
            staged.file.appendText(" ")
            var integrityKind: BackupFailureKind? = null
            try {
                store.restoreV4(stagedFile = staged, preview = preview)
            } catch (ex: BackupRestoreFailure) {
                integrityKind = ex.kind
            }
            assertEquals(BackupFailureKind.INTEGRITY_MISMATCH, integrityKind)
            assertEquals(before, database.portableSnapshotDao().readSnapshot())
        } finally {
            staged?.delete()
            exportFile.delete()
        }
    }

    @Test
    fun inFlightTmdbDetailsAndSeasonRefreshFromPreviousGenerationCannotMutateRestoredDatabase() = runBlocking {
        seedRichDatabase(database)
        val exportFile = File(context.cacheDir, "v4-concurrency-target.json")
        var staged: StagedBackupFile? = null
        try {
            // Prepare a v4 backup containing ONLY movie 777 (no movie 550, no series 888).
            val targetDoc = BackupV4Document(
                exportedAt = exportedAt,
                movies = listOf(BackupV4Movie(tmdbId = 777L, title = "Restored Only Movie", addedAt = exportedAt)),
                series = emptyList()
            )
            exportFile.outputStream().use { BackupV4JsonWriter.writeDocument(it, targetDoc) }
            staged =
                (stagingStore.acquireFromStream({ exportFile.inputStream() }) as BackupAcquireResult.Success).staged
            val preview = (BackupArchiveInspector.inspect(staged.file, today, now, 0) as BackupInspectResult.V4).preview

            val detailsRemoteEntered = CompletableDeferred<Unit>()
            val releaseDetailsRemote = CompletableDeferred<Unit>()
            val metadataStore = RoomMetadataCalendarStore(
                database = database,
                detailsDao = database.detailsDao(),
                seriesDao = database.seriesDao(),
                releaseEventDao = database.releaseEventDao(),
                projector = ReleaseEventProjector(),
                dateSource = TestCalendarDateSource(today),
                restoreGeneration = restoreGeneration
            )
            val appearancePrefs = PortableAppearancePreferences(
                PortableUserPreferencesStore(context, database, database.portableSnapshotDao())
            )
            val detailsRepo = DefaultMediaDetailsRepository(
                detailsDao = database.detailsDao(),
                metadataStore = metadataStore,
                client = object : TmdbDetailsRemoteDataSource {
                    override suspend fun load(tmdbId: Long, mediaType: MediaType): AppResult<TmdbMediaDetailsPayload> {
                        detailsRemoteEntered.complete(Unit)
                        releaseDetailsRemote.await()
                        val ref = ExternalMediaRef(MediaSource.TMDB, tmdbId.toString())
                        return AppResult.Success(
                            TmdbMediaDetailsPayload(
                                details = MediaDetails(
                                    externalRef = ref,
                                    mediaType = mediaType,
                                    title = "Stale TMDB Movie",
                                    originalTitle = null,
                                    overview = "Should NEVER land in restored DB",
                                    posterUrl = null,
                                    backdropUrl = null,
                                    releaseDate = LocalDate.of(2025, 1, 1),
                                    productionStatus = ProductionStatus.RELEASED,
                                    originalLanguage = "en",
                                    runtime = Duration.ofMinutes(100),
                                    episodeRuntime = null,
                                    numberOfSeasons = null,
                                    numberOfEpisodes = null,
                                    genres = emptyList()
                                ),
                                seasons = emptyList(),
                                language = "en-US"
                            )
                        )
                    }
                },
                freshnessPolicy = CacheFreshnessPolicy(Clock.fixed(now, ZoneOffset.UTC)),
                clock = Clock.fixed(now, ZoneOffset.UTC),
                appearancePreferences = appearancePrefs,
                restoreGeneration = restoreGeneration
            )

            // Also spin up an in-flight TMDB season refresh for series 1399 from generation 0.
            val seasonRemoteEntered = CompletableDeferred<Unit>()
            val releaseSeasonRemote = CompletableDeferred<Unit>()
            val seriesRepo = DefaultSeriesRepository(
                seriesDao = database.seriesDao(),
                metadataStore = metadataStore,
                remote = object : TmdbSeasonRemoteDataSource {
                    override suspend fun load(tmdbId: Long, seasonNumber: Int): AppResult<TmdbSeasonPayload> {
                        seasonRemoteEntered.complete(Unit)
                        releaseSeasonRemote.await()
                        val seriesRef = ExternalMediaRef(MediaSource.TMDB, tmdbId.toString())
                        val seasonRef = ExternalMediaRef(MediaSource.TMDB, "99001")
                        return AppResult.Success(
                            TmdbSeasonPayload(
                                season = Season(
                                    seriesRef = seriesRef,
                                    externalRef = seasonRef,
                                    seasonNumber = seasonNumber,
                                    name = "Stale Season",
                                    overview = null,
                                    posterUrl = null,
                                    airDate = LocalDate.of(2025, 1, 1),
                                    episodeCount = 1
                                ),
                                episodes = listOf(
                                    Episode(
                                        seriesRef = seriesRef,
                                        seasonRef = seasonRef,
                                        externalRef = ExternalMediaRef(MediaSource.TMDB, "990011"),
                                        seasonNumber = seasonNumber,
                                        episodeNumber = 1,
                                        title = "Stale Episode",
                                        overview = null,
                                        airDate = LocalDate.of(2025, 1, 1),
                                        runtime = Duration.ofMinutes(45),
                                        stillUrl = null
                                    )
                                ),
                                language = "en-US"
                            )
                        )
                    }
                },
                freshnessPolicy = CacheFreshnessPolicy(Clock.fixed(now, ZoneOffset.UTC)),
                clock = Clock.fixed(now, ZoneOffset.UTC),
                dateSource = TestCalendarDateSource(today),
                appearancePreferences = appearancePrefs,
                restoreGeneration = restoreGeneration
            )

            // Start both TMDB refreshes in generation 0; suspend while HTTP calls are in flight.
            val refreshDeferred = async(Dispatchers.IO) {
                detailsRepo.refreshDetails(tmdbId = 550L, mediaType = MediaType.MOVIE, force = true)
            }
            val seasonDeferred = async(Dispatchers.IO) {
                seriesRepo.refreshSeason(tmdbId = 1399L, seasonNumber = 1, force = true)
            }
            detailsRemoteEntered.await()
            seasonRemoteEntered.await()

            // Run atomic restore to generation 2 while TMDB refreshes are still in flight!
            store.restoreV4(staged, preview)
            val restoredSnapshot = database.portableSnapshotDao().readSnapshot()
            assertEquals(listOf("777"), restoredSnapshot.refs.map { it.externalId })

            // Now let both stale TMDB HTTP responses arrive — generation guards MUST block all writes!
            releaseDetailsRemote.complete(Unit)
            releaseSeasonRemote.complete(Unit)
            val refreshResult = refreshDeferred.await()
            val seasonResult = seasonDeferred.await()
            assertTrue(refreshResult is AppResult.Failure)
            assertEquals(AppError.LocalStorageFailure, (refreshResult as AppResult.Failure).error)
            assertTrue(seasonResult is AppResult.Failure)
            assertEquals(AppError.LocalStorageFailure, (seasonResult as AppResult.Failure).error)

            // Restored database MUST NOT contain stale movie 550, stale series 1399, or any stale metadata!
            assertEquals(restoredSnapshot, database.portableSnapshotDao().readSnapshot())
        } finally {
            staged?.delete()
            exportFile.delete()
        }
    }

    @Test
    fun malformedAndDuplicateBackupsLeaveDatabaseCompletelyUntouched() = runBlocking {
        seedRichDatabase(database)
        val before = database.portableSnapshotDao().readSnapshot()
        val dupMovieJson =
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z",""" +
                """"movies":[{"tmdbId":1,"title":"A","favorite":true},{"tmdbId":1,"title":"B","favorite":true}],""" +
                """"series":[]}"""
        val conflictEpJson =
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[],""" +
                """"series":[{"tmdbId":2,"title":"S","watchedEpisodes":[""" +
                """{"tmdbId":10,"season":1,"episode":1,"watchedAt":"2026-01-01T00:00:00Z"},""" +
                """{"tmdbId":11,"season":1,"episode":1,"watchedAt":"2026-01-02T00:00:00Z"}]}]}"""
        val badPayloads = listOf(
            "{malformed json" to BackupFailureKind.MALFORMED_JSON,
            dupMovieJson to BackupFailureKind.DUPLICATE_IDENTITY,
            conflictEpJson to BackupFailureKind.CONFLICTING_REFERENCE
        )
        for ((payload, expectedKind) in badPayloads) {
            val acquired = stagingStore.acquireFromStream({ payload.byteInputStream() }) as BackupAcquireResult.Success
            try {
                val inspected = BackupArchiveInspector.inspect(acquired.staged.file, today, now, 2)
                assertTrue(inspected is BackupInspectResult.Failure)
                assertEquals(expectedKind, (inspected as BackupInspectResult.Failure).kind)
            } finally {
                acquired.staged.delete()
            }
            assertEquals(before, database.portableSnapshotDao().readSnapshot())
        }
    }
}
