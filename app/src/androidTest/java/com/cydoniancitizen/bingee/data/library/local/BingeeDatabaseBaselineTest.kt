package com.cydoniancitizen.bingee.data.library.local

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.data.importexport.BACKUP_FORMAT_ID
import com.cydoniancitizen.bingee.data.importexport.BackupData
import com.cydoniancitizen.bingee.data.importexport.BackupDataStore
import com.cydoniancitizen.bingee.data.importexport.BackupDocument
import com.cydoniancitizen.bingee.data.importexport.BackupLibraryEntry
import com.cydoniancitizen.bingee.data.importexport.BackupMedia
import com.cydoniancitizen.bingee.data.importexport.BackupPreferences
import com.cydoniancitizen.bingee.data.importexport.BackupRating
import com.cydoniancitizen.bingee.data.importexport.BackupRef
import com.cydoniancitizen.bingee.data.importexport.ValidatedBackupPlan
import com.cydoniancitizen.bingee.data.settings.DataStoreReleaseNotificationPreferences
import com.cydoniancitizen.bingee.data.settings.PortableUserPreferencesStore
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BingeeDatabaseBaselineTest {
    @Suppress("DEPRECATION")
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        requireNotNull(BingeeDatabase::class.java.canonicalName),
        FrameworkSQLiteOpenHelperFactory()
    )

    private lateinit var database: BingeeDatabase
    private val clock = Clock.fixed(Instant.parse("2026-08-06T10:00:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            BingeeDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun createBaselineVersionOneValidatesCanonicalSchema() {
        val db = helper.createDatabase(TEST_DB, 1)
        val validated = helper.runMigrationsAndValidate(TEST_DB, 1, true)

        val expectedTables = listOf(
            "media_entries",
            "external_refs",
            "library_entries",
            "media_details",
            "media_genres",
            "seasons",
            "episodes",
            "episode_watch_progress",
            "movie_watch_progress",
            "series_watch_progress",
            "media_ratings",
            "release_events",
            "calendar_refresh_state",
            "notification_deliveries",
            "portable_preferences",
            "import_provenance_refs",
            "series_state_overrides",
            "background_refresh_attempts"
        )
        expectedTables.forEach { table ->
            val count = validated.query("SELECT COUNT(*) FROM $table").use { c ->
                c.moveToFirst()
                c.getInt(0)
            }
            assertEquals("Expected empty table $table", 0, count)
        }
        validated.query("PRAGMA foreign_key_check").use { cursor ->
            assertEquals(0, cursor.count)
        }

        db.close()
        validated.close()
    }

    @Test
    fun baselineSchemaSupportsAllConsolidatedFeaturesAndConstraints() {
        val name = "bingee-baseline-constraints"
        val db = helper.createDatabase(name, 1)
        db.execSQL("PRAGMA foreign_keys = ON")

        // Same TMDB ID allowed for Movie and Series, plus alias flag, release_year, favorite_added_at, runtime_minutes.
        db.execSQL(
            "INSERT INTO media_entries " +
                "(local_media_id, media_type, title, release_date, release_year, created_at, metadata_updated_at, " +
                "is_favorite, favorite_added_at, runtime_minutes) VALUES " +
                "(1, 'MOVIE', 'Shared Movie', '2010-07-16', 2010, '2026-08-01T00:00:00Z', '2026-08-01T00:00:00Z', " +
                "1, '2026-08-01T01:00:00Z', 148), " +
                "(2, 'SERIES', 'Shared Series', NULL, NULL, '2026-08-01T00:00:00Z', '2026-08-01T00:00:00Z', " +
                "0, NULL, NULL)"
        )
        db.execSQL(
            "INSERT INTO external_refs (local_media_id, source, media_type, external_id, is_alias) VALUES " +
                "(1, 'TMDB', 'MOVIE', '42', 0), " +
                "(1, 'TMDB', 'MOVIE', '101', 1), " +
                "(2, 'TMDB', 'SERIES', '42', 0)"
        )
        db.execSQL(
            "INSERT INTO media_genres (local_media_id, genre_order, name, source, genre_id) VALUES " +
                "(1, 0, 'Sci-Fi', 'TMDB', 878), " +
                "(1, 1, 'Legacy', NULL, NULL)"
        )
        db.execSQL("INSERT INTO series_state_overrides (local_media_id, is_abandoned) VALUES (2, 1)")
        db.execSQL(
            "INSERT INTO seasons (local_season_id, local_media_id, source, external_id, season_number, " +
                "episode_count, metadata_updated_at, episodes_fetched_at, episodes_language, is_known_empty) VALUES " +
                "(10, 2, 'TMDB', NULL, 1, 0, '2026-08-01T00:00:00Z', NULL, 'it-IT', 0)"
        )
        db.execSQL(
            "INSERT INTO episodes (local_episode_id, local_season_id, source, external_id, episode_number, " +
                "title, metadata_updated_at) VALUES " +
                "(100, 10, 'TMDB', '90100', 1, NULL, '2026-08-01T00:00:00Z')"
        )
        db.execSQL(
            "INSERT INTO episode_watch_progress (local_episode_id, watched_at, undo_token) VALUES " +
                "(100, '2026-08-02T20:00:00Z', 'tok-1')"
        )
        db.execSQL(
            "INSERT INTO background_refresh_attempts (local_media_id, attempted_at, last_error, next_retry_at) " +
                "VALUES (1, '2026-08-02T00:00:00Z', 'TIMEOUT', '2026-08-02T01:00:00Z')"
        )
        db.execSQL(
            "INSERT INTO notification_deliveries " +
                "(source, subject_type, subject_external_id, event_type, event_date, lead_days, " +
                "notification_id, delivered_at, claim_token, claim_expires_at_ms) VALUES " +
                "('TMDB', 'MEDIA', '42', 'MOVIE_RELEASE', '2026-08-07', 1, 123, '2026-08-06T10:00:00Z', " +
                "'claim-1', 1754474400000)"
        )
        db.execSQL(
            "INSERT INTO portable_preferences " +
                "(singleton_key, notification_lead_days, notify_movie_releases, notify_season_premieres, " +
                "notify_episode_airings, legacy_bridge_completed, theme, language, hide_episode_spoilers, " +
                "watched_movies_display_mode, watched_tv_series_display_mode, watch_later_movies_display_mode, " +
                "watch_later_tv_series_display_mode, favorites_movies_display_mode, " +
                "favorites_tv_series_display_mode, " +
                "legacy_settings_bridge_completed) VALUES " +
                "(1, 7, 0, 1, 0, 1, 'SYSTEM_DEFAULT', 'ENGLISH', 0, " +
                "'LIST', 'LIST', 'LIST', 'LIST', 'LIST', 'LIST', 1)"
        )

        db.query("PRAGMA foreign_key_check").use { cursor ->
            assertEquals(0, cursor.count)
        }
        db.query("SELECT COUNT(*) FROM external_refs WHERE external_id = '42'").use { cursor ->
            cursor.moveToFirst()
            assertEquals(2, cursor.getInt(0))
        }

        // Deleting a media entry must cascade to background_refresh_attempts.
        db.execSQL("DELETE FROM media_entries WHERE local_media_id = 1")
        db.query("SELECT COUNT(*) FROM background_refresh_attempts").use { cursor ->
            cursor.moveToFirst()
            assertEquals(0, cursor.getInt(0))
        }

        db.close()
    }

    @Test
    fun baselinePersistsFavoritesAndWatchedDates() = runBlocking {
        val movieMediaId = database.portableSnapshotDao().insertMedia(
            MediaEntity(
                mediaType = MediaType.MOVIE,
                title = "Favorite Movie",
                originalTitle = null,
                overview = null,
                posterUrl = null,
                releaseDate = LocalDate.parse("2026-01-01"),
                createdAt = clock.instant(),
                metadataUpdatedAt = clock.instant(),
                isFavorite = true
            )
        )
        database.portableSnapshotDao().insertExternalRef(
            ExternalRefEntity(
                localMediaId = movieMediaId,
                source = MediaSource.TMDB,
                mediaType = MediaType.MOVIE,
                externalId = "1001"
            )
        )
        database.watchProgressDao().setMediaWatchedDate(
            source = MediaSource.TMDB,
            mediaType = MediaType.MOVIE,
            externalId = "1001",
            watchedDate = LocalDate.parse("2026-06-01"),
            now = clock.instant()
        )

        val seriesMediaId = database.portableSnapshotDao().insertMedia(
            MediaEntity(
                mediaType = MediaType.SERIES,
                title = "Watched Series",
                originalTitle = null,
                overview = null,
                posterUrl = null,
                releaseDate = LocalDate.parse("2026-01-01"),
                createdAt = clock.instant(),
                metadataUpdatedAt = clock.instant(),
                isFavorite = false
            )
        )
        database.portableSnapshotDao().insertExternalRef(
            ExternalRefEntity(
                localMediaId = seriesMediaId,
                source = MediaSource.TMDB,
                mediaType = MediaType.SERIES,
                externalId = "1002"
            )
        )
        database.watchProgressDao().setMediaWatchedDate(
            source = MediaSource.TMDB,
            mediaType = MediaType.SERIES,
            externalId = "1002",
            watchedDate = LocalDate.parse("2026-07-01"),
            now = clock.instant()
        )

        val storedMovie = database.portableSnapshotDao().readSnapshot().media.first { it.localMediaId == movieMediaId }
        val storedSeries = database.portableSnapshotDao().readSnapshot().media.first {
            it.localMediaId == seriesMediaId
        }

        assertEquals(true, storedMovie.isFavorite)
        assertEquals(false, storedSeries.isFavorite)
    }

    @Test
    fun baselineDetailsLibraryAndRatingOperationsWork() = runBlocking {
        val mediaId = insertMediaFixture(MediaSource.TMDB, MediaType.MOVIE, "1001", "Baseline Movie")
        database.detailsDao().storeDetails(
            candidate = MediaEntity(
                mediaType = MediaType.MOVIE,
                title = "Baseline Movie",
                originalTitle = null,
                overview = "Overview",
                posterUrl = null,
                releaseDate = LocalDate.parse("2026-01-01"),
                createdAt = clock.instant(),
                metadataUpdatedAt = clock.instant()
            ),
            source = MediaSource.TMDB,
            externalId = "1001",
            details = MediaDetailsEntity(
                localMediaId = mediaId,
                backdropUrl = null,
                productionStatus = "Released",
                originalLanguage = "en",
                runtimeMinutes = 120,
                episodeRuntimeMinutes = null,
                numberOfSeasons = null,
                numberOfEpisodes = null,
                detailsFetchedAt = clock.instant()
            ),
            genres = emptyList()
        )
        database.portableSnapshotDao().insertMembership(
            LibraryMembershipEntity(localMediaId = mediaId, addedAt = clock.instant())
        )

        val libraryItem = database.libraryDao().observeLibraryItem(MediaSource.TMDB, MediaType.MOVIE, "1001").first()
        assertNotNull(libraryItem)
        assertEquals("Baseline Movie", libraryItem?.media?.title)

        database.ratingDao().setRating(MediaSource.TMDB, MediaType.MOVIE, "1001", 9, clock.instant())
        val rating = database.ratingDao().observeRating(MediaSource.TMDB, MediaType.MOVIE, "1001").first()
        assertEquals(9, rating?.ratingValue)
    }

    @Test
    fun backupV1RestoreAgainstBaselineVersionOne() = runBlocking {
        val backupDataStore = createBackupDataStore()
        val now = clock.instant()
        val doc = BackupDocument(
            formatId = BACKUP_FORMAT_ID,
            schemaVersion = 1,
            exportedAt = now,
            data = BackupData(
                media = listOf(
                    BackupMedia(
                        primaryRef = BackupRef(MediaSource.TMDB, "101"),
                        externalRefs = listOf(BackupRef(MediaSource.TMDB, "101")),
                        mediaType = MediaType.MOVIE,
                        title = "V1 Backup Movie",
                        originalTitle = null,
                        overview = null,
                        posterUrl = null,
                        releaseDate = LocalDate.parse("2025-01-01")
                    )
                ),
                seasons = emptyList(),
                episodes = emptyList(),
                library = listOf(BackupLibraryEntry(BackupRef(MediaSource.TMDB, "101"), now)),
                movieProgress = emptyList(),
                episodeProgress = emptyList(),
                ratings = listOf(BackupRating(BackupRef(MediaSource.TMDB, "101"), 8, now, now)),
                preferences = BackupPreferences(1, true, true, true)
            )
        )

        val plan = ValidatedBackupPlan(doc)
        backupDataStore.restore(plan)

        val library = database.libraryDao().observeLibraryItem(MediaSource.TMDB, MediaType.MOVIE, "101").first()
        assertNotNull(library)
        assertEquals("V1 Backup Movie", library?.media?.title)

        val rating = database.ratingDao().observeRating(MediaSource.TMDB, MediaType.MOVIE, "101").first()
        assertEquals(8, rating?.ratingValue)
    }

    @Test
    fun openingLegacyVersion12DatabaseFailsWithoutDestructiveFallback() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "bingee-legacy-v12-no-fallback"
        context.deleteDatabase(name)
        val legacyFile = context.getDatabasePath(name)
        legacyFile.parentFile?.mkdirs()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(legacyFile, null).use { legacy ->
            legacy.version = 12
        }

        val reopened = Room.databaseBuilder(context, BingeeDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
        try {
            reopened.openHelper.writableDatabase
            fail("Expected Room to reject legacy v12 database without destructive fallback")
        } catch (expected: IllegalStateException) {
            assertTrue(
                expected.message.orEmpty().contains("downgrade", ignoreCase = true) ||
                    expected.message.orEmpty().contains("migration", ignoreCase = true)
            )
        } finally {
            reopened.close()
            context.deleteDatabase(name)
        }
    }

    private fun createBackupDataStore(): BackupDataStore {
        val notificationPrefs = DataStoreReleaseNotificationPreferences(
            ApplicationProvider.getApplicationContext(),
            database,
            database.portableSnapshotDao()
        )

        return BackupDataStore(
            database = database,
            snapshotDao = database.portableSnapshotDao(),
            releaseEventDao = database.releaseEventDao(),
            notificationPreferences = notificationPrefs,
            portableUserPreferences = PortableUserPreferencesStore(
                ApplicationProvider.getApplicationContext(),
                database,
                database.portableSnapshotDao()
            )
        )
    }

    private suspend fun insertMediaFixture(source: MediaSource, type: MediaType, extId: String, title: String): Long {
        val mediaId = database.portableSnapshotDao().insertMedia(
            MediaEntity(
                mediaType = type,
                title = title,
                originalTitle = null,
                overview = null,
                posterUrl = null,
                releaseDate = null,
                createdAt = clock.instant(),
                metadataUpdatedAt = clock.instant()
            )
        )
        database.portableSnapshotDao().insertExternalRef(
            ExternalRefEntity(localMediaId = mediaId, source = source, mediaType = type, externalId = extId)
        )
        return mediaId
    }

    private companion object {
        const val TEST_DB = "bingee-baseline-1"
    }
}
