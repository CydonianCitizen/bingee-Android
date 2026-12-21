package com.cydoniancitizen.bingee.data.library.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.core.model.SeriesTrackingState
import com.cydoniancitizen.bingee.core.result.AppResult
import com.cydoniancitizen.bingee.data.library.DefaultLibraryRepository
import com.cydoniancitizen.bingee.testutil.TestCalendarDateSource
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SeriesAndProgressDaoTest {
    private lateinit var database: BingeeDatabase
    private lateinit var libraryDao: LibraryDao
    private lateinit var seriesDao: SeriesDao
    private lateinit var progressDao: WatchProgressDao
    private lateinit var dateSource: TestCalendarDateSource
    private val now = Instant.parse("2026-08-03T12:00:00Z")
    private val today = LocalDate.of(2026, 8, 3)

    @Before
    fun createDatabase() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, BingeeDatabase::class.java).build()
        libraryDao = database.libraryDao()
        seriesDao = database.seriesDao()
        progressDao = database.watchProgressDao()
        dateSource = TestCalendarDateSource(today)
        runBlocking {
            addMedia("100", MediaType.SERIES, "Series")
            addMedia("200", MediaType.MOVIE, "Movie")
        }
    }

    @After
    fun closeDatabase() = database.close()

    @Test
    fun episodeDateEditPreservesCompletionOtherProgressAndRefreshedMetadata() = runBlocking {
        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "100",
            season("11", 1),
            listOf(episode("101", 1, airDate = today.minusDays(10)), episode("102", 2, airDate = null)),
            now
        )
        progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, now)
        progressDao.markEpisodeWatched(MediaSource.TMDB, "102", today, now.plusSeconds(1))
        val before = database.portableSnapshotDao().readSnapshot()
        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            progressDao.setEpisodeWatchedDate(MediaSource.TMDB, "101", today.minusDays(1), now, today, ZoneOffset.UTC)
        )
        val after = database.portableSnapshotDao().readSnapshot()
        assertEquals(before.seriesProgress, after.seriesProgress)
        assertEquals(before.episodeProgress.size, after.episodeProgress.size)
        val firstId = storedSeason("11").episodes.first().episode.localEpisodeId
        assertEquals(
            before.episodeProgress.map {
                if (it.localEpisodeId ==
                    firstId
                ) {
                    it.copy(watchedAt = now.minusSeconds(86400))
                } else {
                    it
                }
            },
            after.episodeProgress
        )
        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "100",
            season("11", 1),
            listOf(episode("101", 1, title = "Refreshed", airDate = today.minusDays(10))),
            now.plusSeconds(2)
        )
        assertEquals(after.episodeProgress, database.portableSnapshotDao().readSnapshot().episodeProgress)
    }

    @Test
    fun episodeDateEditRejectsInvalidDatesAndDoesNotRecreateUnwatchedProgress() = runBlocking {
        storeRegularEpisodes()
        progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, now)
        val before = database.portableSnapshotDao().readSnapshot().episodeProgress
        listOf(today.plusDays(1), today.minusDays(1)).forEach { date ->
            assertEquals(
                ProgressWriteOutcome.INCOMPLETE,
                progressDao.setEpisodeWatchedDate(MediaSource.TMDB, "101", date, now, today, ZoneOffset.UTC)
            )
        }
        assertEquals(before, database.portableSnapshotDao().readSnapshot().episodeProgress)
        progressDao.markEpisodeUnwatched(MediaSource.TMDB, "101")
        assertEquals(
            ProgressWriteOutcome.INCOMPLETE,
            progressDao.setEpisodeWatchedDate(MediaSource.TMDB, "101", today, now, today, ZoneOffset.UTC)
        )
        assertTrue(database.portableSnapshotDao().readSnapshot().episodeProgress.isEmpty())
        progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, now.plusSeconds(1))
        assertEquals(
            ProgressWriteOutcome.INCOMPLETE,
            progressDao.setEpisodeWatchedDate(MediaSource.TMDB, "101", today, now, today, ZoneOffset.UTC)
        )
        assertEquals(
            now.plusSeconds(1),
            database.portableSnapshotDao().readSnapshot().episodeProgress.single().watchedAt
        )
    }

    @Test
    fun concurrentEpisodeDateEditCannotUndoUnwatch() = runBlocking {
        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "100",
            season("11", 1),
            listOf(episode("101", 1, airDate = today.minusDays(10))),
            now
        )
        progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, now)
        val start = CompletableDeferred<Unit>()
        val edit = async(Dispatchers.Default) {
            start.await()
            progressDao.setEpisodeWatchedDate(MediaSource.TMDB, "101", today.minusDays(1), now, today, ZoneOffset.UTC)
        }
        val unwatch = async(Dispatchers.Default) {
            start.await()
            progressDao.markEpisodeUnwatched(MediaSource.TMDB, "101")
        }
        start.complete(Unit)
        assertTrue(edit.await() in setOf(ProgressWriteOutcome.SUCCESS, ProgressWriteOutcome.INCOMPLETE))
        assertEquals(ProgressWriteOutcome.SUCCESS, unwatch.await())
        assertTrue(database.portableSnapshotDao().readSnapshot().episodeProgress.isEmpty())
    }

    @Test
    fun emptySeasonEvidenceNeedsAResponseAndIsInvalidatedByNewMetadata() = runBlocking {
        val empty = season("11", 1).copy(episodeCount = 0)
        seriesDao.upsertSeasonSummaries(MediaSource.TMDB, "100", listOf(empty))
        assertFalse(storedSeason("11").season.isKnownEmpty)

        val result = seriesDao.storeSeasonEpisodes(MediaSource.TMDB, "100", empty, emptyList(), now)
        assertTrue(result.season.isKnownEmpty)
        assertTrue(storedSeason("11").season.isKnownEmpty)
        seriesDao.upsertSeasonSummaries(MediaSource.TMDB, "100", listOf(empty.copy(name = "Updated")))
        assertTrue(storedSeason("11").season.isKnownEmpty)

        seriesDao.upsertSeasonSummaries(MediaSource.TMDB, "100", listOf(empty.copy(episodeCount = 1)))
        assertFalse(storedSeason("11").season.isKnownEmpty)
        seriesDao.upsertSeasonSummaries(MediaSource.TMDB, "100", listOf(empty))
        assertFalse(storedSeason("11").season.isKnownEmpty)

        // A contradictory response must not claim empty while retained episode rows still exist.
        seriesDao.storeSeasonEpisodes(MediaSource.TMDB, "100", empty, listOf(episode("101", 1)), now)
        val contradictory = seriesDao.storeSeasonEpisodes(MediaSource.TMDB, "100", empty, emptyList(), now)
        assertFalse(contradictory.season.isKnownEmpty)
        assertFalse(storedSeason("11").season.isKnownEmpty)
    }

    @Test
    fun seasonZeroAndRegularEpisodesAreOrderedObservedAndProviderAware() = runBlocking {
        seriesDao.upsertSeasonSummaries(
            MediaSource.TMDB,
            "100",
            listOf(season("11", 1), season("10", 0))
        )
        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "100",
            season("11", 1),
            listOf(episode("102", 2, title = "Second"), episode("101", 1, title = "First")),
            now
        )

        val rows = seriesDao.observeSeriesSeasons(MediaSource.TMDB, "100").first()

        assertEquals(listOf(0, 1), rows.map { it.season.seasonNumber })
        assertEquals(listOf(1, 2), rows[1].episodes.map { it.episode.episodeNumber })
        assertEquals("First", rows[1].episodes.first().episode.title)
        assertEquals("11", seriesDao.getSeasonForSeries(MediaSource.TMDB, "100", 1)?.externalId)
    }

    @Test
    fun metadataRefreshIsAtomicRetainsUnmatchedRowsAndPreservesProgressTimestamp() = runBlocking {
        storeRegularEpisodes()
        val firstWatchedAt = now.minusSeconds(3600)
        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, firstWatchedAt)
        )

        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "100",
            season("11", 1, name = "Updated"),
            listOf(episode("101", 1, title = "Updated first")),
            now.plusSeconds(60)
        )

        val refreshed = storedSeason("11")
        assertEquals(listOf(1, 2, 3), refreshed.episodes.map { it.episode.episodeNumber })
        assertEquals("Updated first", refreshed.episodes.first().episode.title)
        assertEquals(firstWatchedAt, refreshed.episodes.first().progress?.watchedAt)
        assertEquals(now.plusSeconds(60), refreshed.season.episodesFetchedAt)

        try {
            seriesDao.storeSeasonEpisodes(
                MediaSource.TMDB,
                "100",
                season("11", 1, name = "Must roll back"),
                listOf(
                    episode("101", 1, title = "Partial update"),
                    episode("102", 1, title = "Conflicting number")
                ),
                now.plusSeconds(120)
            )
            throw AssertionError("Expected identity conflict")
        } catch (_: IllegalStateException) {
            // The transaction must restore both metadata and freshness.
        }

        val rolledBack = storedSeason("11")
        assertEquals("Updated", rolledBack.season.name)
        assertEquals("Updated first", rolledBack.episodes.first().episode.title)
        assertEquals(now.plusSeconds(60), rolledBack.season.episodesFetchedAt)
        assertEquals(firstWatchedAt, rolledBack.episodes.first().progress?.watchedAt)
    }

    @Test
    fun seasonBatchAddsEpisodesAndRepeatedPersistenceIsIdempotent() = runBlocking {
        storeRegularEpisodes()
        val watchedAt = now.minusSeconds(1800)
        progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, watchedAt)
        val refresh = listOf(
            episode("101", 1, title = "Updated first"),
            episode("104", 4, title = "New fourth")
        )

        repeat(2) {
            seriesDao.storeSeasonEpisodes(
                MediaSource.TMDB,
                "100",
                season("11", 1, name = "Updated"),
                refresh,
                now.plusSeconds(60)
            )
        }

        val stored = storedSeason("11")
        assertEquals(listOf(1, 2, 3, 4), stored.episodes.map { it.episode.episodeNumber })
        assertEquals("Updated first", stored.episodes.first().episode.title)
        assertEquals("New fourth", stored.episodes.last().episode.title)
        assertEquals(4, stored.episodes.map { it.episode.localEpisodeId }.distinct().size)
        assertEquals(watchedAt, stored.episodes.first().progress?.watchedAt)
    }

    @Test
    fun renumberedEpisodeKeepsLocalIdAndProgressWhileNewEpisodeStartsUnwatched() = runBlocking {
        storeRegularEpisodes()
        progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, now)
        val original = storedSeason("11").episodes.first { it.episode.externalId == "101" }.episode.localEpisodeId
        val result = seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "100",
            season("11", 1),
            listOf(episode("replacement", 1), episode("101", 4), episode("replacement", 1, title = "Latest")),
            now.plusSeconds(60)
        )
        assertEquals(2, result.episodes.size)
        val rows = storedSeason("11").episodes
        val moved = rows.first { it.episode.externalId == "101" }
        val replacement = rows.first { it.episode.externalId == "replacement" }
        assertEquals(original, moved.episode.localEpisodeId)
        assertEquals(4, moved.episode.episodeNumber)
        assertEquals(now, moved.progress?.watchedAt)
        assertTrue(replacement.episode.localEpisodeId != original)
        assertEquals(1, replacement.episode.episodeNumber)
        assertEquals("Latest", replacement.episode.title)
        assertNull(replacement.progress)
    }

    @Test
    fun swappedEpisodeNumbersPreserveBothLocalIdsAndProgress() = runBlocking {
        storeRegularEpisodes()
        val t1 = now.minusSeconds(120)
        val t2 = now.minusSeconds(60)
        progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, t1)
        progressDao.markEpisodeWatched(MediaSource.TMDB, "102", today, t2)
        val before = storedSeason("11").episodes.associate { it.episode.externalId to it.episode.localEpisodeId }

        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "100",
            season("11", 1),
            listOf(
                episode("101", 2, title = "Moved Second"),
                episode("102", 1, title = "Moved First"),
                episode("103", 3, airDate = today.plusDays(1))
            ),
            now.plusSeconds(60)
        )

        val rows = storedSeason("11").episodes.associateBy { it.episode.externalId }
        assertEquals(before.getValue("101"), rows.getValue("101").episode.localEpisodeId)
        assertEquals(2, rows.getValue("101").episode.episodeNumber)
        assertEquals(t1, rows.getValue("101").progress?.watchedAt)
        assertEquals(before.getValue("102"), rows.getValue("102").episode.localEpisodeId)
        assertEquals(1, rows.getValue("102").episode.episodeNumber)
        assertEquals(t2, rows.getValue("102").progress?.watchedAt)
    }

    @Test
    fun episodeMovedAcrossSeasonsAndSpecialsPreservesLocalIdAndProgress() = runBlocking {
        storeRegularEpisodes()
        val watchedAt = now.minusSeconds(300)
        progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, watchedAt)
        val originalId = storedSeason("11").episodes.first { it.episode.externalId == "101" }.episode.localEpisodeId

        // Move verified TMDB episode 101 from Season 1 to Season 2 #1.
        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "100",
            season("12", 2).copy(episodeCount = 1),
            listOf(episode("101", 1, title = "Relocated to S2")),
            now.plusSeconds(60)
        )
        val season2Row = storedSeason("12").episodes.single()
        assertEquals(originalId, season2Row.episode.localEpisodeId)
        assertEquals(watchedAt, season2Row.progress?.watchedAt)
        assertFalse(storedSeason("11").episodes.any { it.episode.externalId == "101" })

        // Move verified TMDB episode 101 from Season 2 into Season 0 Specials #1.
        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "100",
            season("10", 0).copy(episodeCount = 1),
            listOf(episode("101", 1, title = "Relocated Special")),
            now.plusSeconds(120)
        )
        val specialRow = storedSeason("10").episodes.single()
        assertEquals(originalId, specialRow.episode.localEpisodeId)
        assertEquals(watchedAt, specialRow.progress?.watchedAt)
        assertTrue(storedSeason("12").episodes.isEmpty())
    }

    @Test
    fun episodeIdentityConflictsRejectTransferAndPreserveWatchedProgress() = runBlocking {
        storeRegularEpisodes()
        val watchedAt = now.minusSeconds(600)
        progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, watchedAt)
        val originalId = storedSeason("11").episodes.first { it.episode.externalId == "101" }.episode.localEpisodeId

        // Ambiguous replacement of a watched episode at #1 without relocating 101 must fail and keep 101 untouched.
        var rejectedWatchedConflict = false
        try {
            seriesDao.storeSeasonEpisodes(
                MediaSource.TMDB,
                "100",
                season("11", 1),
                listOf(episode("999", 1, title = "Different Episode")),
                now.plusSeconds(60)
            )
        } catch (_: IllegalStateException) {
            rejectedWatchedConflict = true
        }
        assertTrue(rejectedWatchedConflict)
        val afterConflict = storedSeason("11").episodes.first { it.episode.externalId == "101" }
        assertEquals(originalId, afterConflict.episode.localEpisodeId)
        assertEquals(watchedAt, afterConflict.progress?.watchedAt)
        assertFalse(storedSeason("11").episodes.any { it.episode.externalId == "999" })

        // Another series trying to claim episode 101 must be rejected.
        addMedia("300", MediaType.SERIES, "Other Series")
        var rejectedCrossSeries = false
        try {
            seriesDao.storeSeasonEpisodes(
                MediaSource.TMDB,
                "300",
                season("31", 1),
                listOf(episode("101", 1)),
                now.plusSeconds(60)
            )
        } catch (_: IllegalStateException) {
            rejectedCrossSeries = true
        }
        assertTrue(rejectedCrossSeries)
        assertEquals(
            originalId,
            storedSeason("11").episodes.first {
                it.episode.externalId == "101"
            }.episode.localEpisodeId
        )

        // An unwatched stale cached episode (#2) may be cleanly replaced without touching watched #1.
        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "100",
            season("11", 1),
            listOf(episode("101", 1), episode("998", 2, title = "Replacement Unwatched")),
            now.plusSeconds(120)
        )
        val afterReplace = storedSeason("11").episodes.associateBy { it.episode.externalId }
        assertEquals(watchedAt, afterReplace.getValue("101").progress?.watchedAt)
        assertNull(afterReplace.getValue("998").progress)
    }

    @Test
    fun stubSeasonsWithoutRemoteIdAndEpisodesWithoutTitleHydrateInPlaceAndKeepSharedTmdbIdIsolated() = runBlocking {
        val snapshotDao = database.portableSnapshotDao()
        // Movie and Series sharing TMDB ID "42" with year-only stub metadata (no media_details, no release_date).
        val movieId = snapshotDao.insertMedia(
            MediaEntity(
                mediaType = MediaType.MOVIE,
                title = "Shared Movie",
                originalTitle = null,
                overview = null,
                posterUrl = null,
                releaseDate = null,
                releaseYear = 2010,
                createdAt = Instant.EPOCH,
                metadataUpdatedAt = Instant.EPOCH
            )
        )
        snapshotDao.insertExternalRef(ExternalRefEntity(movieId, MediaSource.TMDB, MediaType.MOVIE, "42"))
        snapshotDao.insertMembership(LibraryMembershipEntity(movieId, now))
        snapshotDao.insertMovieProgress(MovieWatchProgressEntity(movieId, now))

        val seriesId = snapshotDao.insertMedia(
            MediaEntity(
                mediaType = MediaType.SERIES,
                title = "Shared Series",
                originalTitle = null,
                overview = null,
                posterUrl = null,
                releaseDate = null,
                releaseYear = 2019,
                createdAt = Instant.EPOCH,
                metadataUpdatedAt = Instant.EPOCH
            )
        )
        snapshotDao.insertExternalRef(ExternalRefEntity(seriesId, MediaSource.TMDB, MediaType.SERIES, "42"))
        snapshotDao.insertMembership(LibraryMembershipEntity(seriesId, now))

        // Multiple stub seasons with NULL external_id (including Season 0 specials) and title-less episodes.
        val stubSpecialSeasonId = snapshotDao.insertSeason(
            SeasonEntity(
                localMediaId = seriesId,
                source = MediaSource.TMDB,
                externalId = null,
                seasonNumber = 0,
                name = null,
                overview = null,
                posterUrl = null,
                airDate = null,
                episodeCount = 0,
                metadataUpdatedAt = Instant.EPOCH,
                episodesFetchedAt = null
            )
        )
        val stubRegularSeasonId = snapshotDao.insertSeason(
            SeasonEntity(
                localMediaId = seriesId,
                source = MediaSource.TMDB,
                externalId = null,
                seasonNumber = 1,
                name = null,
                overview = null,
                posterUrl = null,
                airDate = null,
                episodeCount = 0,
                metadataUpdatedAt = Instant.EPOCH,
                episodesFetchedAt = null
            )
        )
        val specialEpId = snapshotDao.insertEpisode(
            EpisodeEntity(
                localSeasonId = stubSpecialSeasonId,
                source = MediaSource.TMDB,
                externalId = "42001",
                episodeNumber = 1,
                title = null,
                overview = null,
                airDate = null,
                runtimeMinutes = null,
                stillUrl = null,
                metadataUpdatedAt = Instant.EPOCH
            )
        )
        val regularEpId = snapshotDao.insertEpisode(
            EpisodeEntity(
                localSeasonId = stubRegularSeasonId,
                source = MediaSource.TMDB,
                externalId = "42002",
                episodeNumber = 1,
                title = null,
                overview = null,
                airDate = null,
                runtimeMinutes = null,
                stillUrl = null,
                metadataUpdatedAt = Instant.EPOCH
            )
        )
        snapshotDao.insertEpisodeProgress(EpisodeWatchProgressEntity(specialEpId, now.minusSeconds(120)))
        snapshotDao.insertEpisodeProgress(EpisodeWatchProgressEntity(regularEpId, now.minusSeconds(60)))

        // Backfill release events must tolerate stub seasons with NULL external_id and release_date == NULL.
        database.releaseEventDao().backfill(now)

        val repo = DefaultLibraryRepository(
            libraryDao,
            progressDao,
            database.ratingDao(),
            Clock.fixed(now, ZoneOffset.UTC),
            dateSource,
            Dispatchers.Default,
            historyDatabase = database
        )
        val entries = (repo.observeEntries().first() as AppResult.Success).value
        val movieEntry = entries.single { it.mediaRef.externalId == "42" && it.mediaType == MediaType.MOVIE }
        val seriesEntry = entries.single { it.mediaRef.externalId == "42" && it.mediaType == MediaType.SERIES }
        assertNull(movieEntry.releaseDate)
        assertEquals(2010, movieEntry.releaseYear)
        assertNull(seriesEntry.releaseDate)
        assertEquals(2019, seriesEntry.releaseYear)
        // Stub season without explicit series completion must stay WATCHING, not WATCHED.
        assertEquals(SeriesTrackingState.WATCHING, seriesEntry.serialState)

        // Hydrate stub Season 1 via TMDB metadata -> must update in place preserving IDs and progress.
        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "42",
            season("5001", 1).copy(episodeCount = 2),
            listOf(episode("42002", 1, title = "Hydrated Pilot"), episode("42003", 2, title = "Episode Two")),
            now.plusSeconds(60)
        )
        val hydratedSeasons = seriesDao.observeSeriesSeasons(MediaSource.TMDB, "42").first()
        val hydratedS1 = hydratedSeasons.single { it.season.seasonNumber == 1 }
        assertEquals(stubRegularSeasonId, hydratedS1.season.localSeasonId)
        assertEquals("5001", hydratedS1.season.externalId)
        val hydratedEp1 = hydratedS1.episodes.first { it.episode.externalId == "42002" }
        assertEquals(regularEpId, hydratedEp1.episode.localEpisodeId)
        assertEquals("Hydrated Pilot", hydratedEp1.episode.title)
        assertEquals(now.minusSeconds(60), hydratedEp1.progress?.watchedAt)
        val untouchedSpecial = hydratedSeasons.single { it.season.seasonNumber == 0 }
        assertNull(untouchedSpecial.season.externalId)
        assertEquals(now.minusSeconds(120), untouchedSpecial.episodes.single().progress?.watchedAt)
    }

    @Test
    fun explicitSeriesCompletionRemainsRecognizableBeforeMetadataRecovery() = runBlocking {
        val snapshotDao = database.portableSnapshotDao()
        val seriesId = snapshotDao.insertMedia(
            MediaEntity(
                mediaType = MediaType.SERIES,
                title = "Completed Stub Series",
                originalTitle = null,
                overview = null,
                posterUrl = null,
                releaseDate = null,
                releaseYear = 2022,
                createdAt = Instant.EPOCH,
                metadataUpdatedAt = Instant.EPOCH
            )
        )
        snapshotDao.insertExternalRef(ExternalRefEntity(seriesId, MediaSource.TMDB, MediaType.SERIES, "777"))
        snapshotDao.insertMembership(LibraryMembershipEntity(seriesId, now))
        val stubSeasonId = snapshotDao.insertSeason(
            SeasonEntity(
                localMediaId = seriesId,
                source = MediaSource.TMDB,
                externalId = null,
                seasonNumber = 1,
                name = null,
                overview = null,
                posterUrl = null,
                airDate = null,
                episodeCount = 0,
                metadataUpdatedAt = Instant.EPOCH,
                episodesFetchedAt = null
            )
        )
        val epId = snapshotDao.insertEpisode(
            EpisodeEntity(
                localSeasonId = stubSeasonId,
                source = MediaSource.TMDB,
                externalId = "77701",
                episodeNumber = 1,
                title = null,
                overview = null,
                airDate = null,
                runtimeMinutes = null,
                stillUrl = null,
                metadataUpdatedAt = Instant.EPOCH
            )
        )
        snapshotDao.insertEpisodeProgress(EpisodeWatchProgressEntity(epId, now.minusSeconds(60)))
        val manualDate = today.minusDays(5)
        snapshotDao.insertSeriesProgress(SeriesWatchProgressEntity(seriesId, manualDate, now))

        val repo = DefaultLibraryRepository(
            libraryDao,
            progressDao,
            database.ratingDao(),
            Clock.fixed(now, ZoneOffset.UTC),
            dateSource,
            Dispatchers.Default,
            historyDatabase = database
        )
        val entry = (repo.observeEntries().first() as AppResult.Success).value
            .single { it.mediaRef.externalId == "777" }
        assertEquals(SeriesTrackingState.WATCHED, entry.serialState)
        assertEquals(manualDate, entry.watchedDate)
        val progress = (entry.progress as com.cydoniancitizen.bingee.core.model.LibraryProgress.Series).progress
        assertEquals(com.cydoniancitizen.bingee.core.model.SeriesMetadataState.MISSING, progress.metadataState)
        assertTrue(progress.hasExplicitCompletion)
        assertTrue(progress.isComplete)

        val personalViewing = (repo.observePersonalViewing().first() as AppResult.Success).value
            .single { it.mediaRef.externalId == "777" }
        assertTrue(personalViewing.isCompletedTitle)
        assertEquals(2022, personalViewing.releaseYear)

        // Editing completion date remains allowed while explicitly completed with missing metadata.
        val updatedDate = today.minusDays(2)
        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            progressDao.setMediaWatchedDate(MediaSource.TMDB, MediaType.SERIES, "777", updatedDate, now, today)
        )
    }

    @Test
    fun libraryProgressAggregatesPersonalRowsAndSkipsMetadataOnlyCache() = runBlocking {
        storeRegularEpisodes()
        val watchedAt = now.minusSeconds(900)
        progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, watchedAt)
        progressDao.markMovieWatched(MediaSource.TMDB, "200", now)

        addMedia("300", MediaType.SERIES, "Cached only")
        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "300",
            season("31", 1),
            listOf(episode("301", 1)),
            now
        )
        libraryDao.removeMembership(MediaSource.TMDB, MediaType.SERIES, "300")

        addMedia("400", MediaType.MOVIE, "Favorite only")
        libraryDao.updateFavoriteState(MediaSource.TMDB, MediaType.MOVIE, "400", true)
        libraryDao.removeMembership(MediaSource.TMDB, MediaType.MOVIE, "400")

        val rows = libraryDao.observeLibraryProgress(today).first()
        val seriesId = libraryDao.getMediaByExternalRef(MediaSource.TMDB, MediaType.SERIES, "100")!!.localMediaId
        val movieId = libraryDao.getMediaByExternalRef(MediaSource.TMDB, MediaType.MOVIE, "200")!!.localMediaId
        val cachedId = libraryDao.getMediaByExternalRef(MediaSource.TMDB, MediaType.SERIES, "300")!!.localMediaId
        val favoriteId = libraryDao.getMediaByExternalRef(MediaSource.TMDB, MediaType.MOVIE, "400")!!.localMediaId

        assertEquals(setOf(seriesId, movieId, favoriteId), rows.map { it.localMediaId }.toSet())
        assertFalse(rows.any { it.localMediaId == cachedId })
        rows.first { it.localMediaId == movieId }.also {
            assertEquals(now, it.movieWatchedAt)
            assertEquals(0, it.trackableEpisodes)
        }
        rows.first { it.localMediaId == seriesId }.also {
            assertEquals(1, it.watchedEpisodes)
            assertEquals(2, it.trackableEpisodes)
            assertEquals(0, it.completedSeasons)
            assertEquals(1, it.trackableSeasons)
        }
        assertNull(rows.first { it.localMediaId == favoriteId }.movieWatchedAt)
    }

    @Test
    fun partiallyCachedCaughtUpSeriesStaysWatchingButLeavesContinueWatching() = runBlocking {
        storeRegularEpisodes()
        progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, now)
        progressDao.markEpisodeWatched(MediaSource.TMDB, "102", today, now)
        seriesDao.upsertSeasonSummaries(MediaSource.TMDB, "100", listOf(season("12", 2)))

        assertTrue(libraryDao.observeContinueWatchingRows(MediaSource.TMDB, today).first().isEmpty())
        val row = libraryDao.observeLibraryProgress(today).first().single { it.mediaType == MediaType.SERIES }
        assertFalse(row.hasSufficientCoverage)
        assertEquals(2, row.watchedEpisodes)
        assertEquals(2, row.trackableEpisodes)

        val repository = DefaultLibraryRepository(
            libraryDao,
            progressDao,
            database.ratingDao(),
            Clock.fixed(now, ZoneOffset.UTC),
            dateSource,
            kotlinx.coroutines.Dispatchers.Default,
            historyDatabase = database
        )

        // Missing season 2 episodes mean completion cannot be claimed, so the canonical state stays
        // conservatively WATCHING even though every cached regular episode is watched.
        val entry = (repository.observeEntries().first() as AppResult.Success).value
            .single { it.mediaRef.externalId == "100" }
        assertEquals(SeriesTrackingState.WATCHING, entry.serialState)

        // Continue Watching is the actionable shelf: it needs an unwatched trackable regular episode,
        // and 2 of 2 leaves nothing to resume.
        val result = repository.observeContinueWatching().first()

        assertTrue(result is AppResult.Success)
        assertTrue((result as AppResult.Success).value.isEmpty())
    }

    @Test
    fun undoRequiresTheWinningInsertEvenWhenConcurrentWritesShareATimestamp() = runBlocking {
        storeRegularEpisodes()
        val start = CompletableDeferred<Unit>()
        val writers = listOf("home", null).map { token ->
            async(Dispatchers.IO) {
                start.await()
                progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, now, token)
            }
        }
        start.complete(Unit)
        val outcomes = writers.map { it.await() }
        assertEquals(setOf(ProgressWriteOutcome.SUCCESS, ProgressWriteOutcome.UNCHANGED), outcomes.toSet())
        val homeWon = outcomes.first() == ProgressWriteOutcome.SUCCESS
        assertEquals(outcomes.first(), progressDao.undoEpisodeWatch(MediaSource.TMDB, "101", "home"))
        assertEquals(if (homeWon) null else now, storedSeason("11").episodes.first().progress?.watchedAt)
        assertEquals(ProgressWriteOutcome.UNCHANGED, progressDao.undoEpisodeWatch(MediaSource.TMDB, "101", "home"))
    }

    @Test
    fun editedOrRecreatedWatchRejectsOldUndoEvenWithOriginalTimestamp() = runBlocking {
        storeRegularEpisodes()
        val source = MediaSource.TMDB
        progressDao.markEpisodeWatched(source, "101", today, now)
        progressDao.markEpisodeWatched(source, "102", today, now, "first")
        val edited = today.minusDays(1)
        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            progressDao.setEpisodeWatchedDate(source, "102", edited, now, today, ZoneOffset.UTC)
        )
        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            progressDao.setEpisodeWatchedDate(source, "102", today, now.minusSeconds(86400), today, ZoneOffset.UTC)
        )
        assertEquals(ProgressWriteOutcome.UNCHANGED, progressDao.undoEpisodeWatch(source, "102", "first"))
        assertEquals(now, storedSeason("11").episodes[1].progress?.watchedAt)
        progressDao.markEpisodeUnwatched(source, "102")
        progressDao.markEpisodeWatched(source, "102", today, now, "second")
        assertEquals(ProgressWriteOutcome.UNCHANGED, progressDao.undoEpisodeWatch(source, "102", "first"))
        assertEquals(now, storedSeason("11").episodes[1].progress?.watchedAt)
        assertEquals(1, database.portableSnapshotDao().readSnapshot().seriesProgress.size)
        assertEquals(ProgressWriteOutcome.SUCCESS, progressDao.undoEpisodeWatch(source, "102", "second"))
        assertEquals(ProgressWriteOutcome.UNCHANGED, progressDao.undoEpisodeWatch(source, "102", "second"))
        assertNull(storedSeason("11").episodes[1].progress)
    }

    @Test
    fun widgetInsertBeforeHomeKeepsItsWatchAndCompletion() = runBlocking {
        storeRegularEpisodes()
        val source = MediaSource.TMDB
        progressDao.markEpisodeWatched(source, "101", today, now)
        progressDao.markEpisodeWatched(source, "102", today, now)
        assertEquals(ProgressWriteOutcome.UNCHANGED, progressDao.markEpisodeWatched(source, "102", today, now, "home"))
        assertEquals(ProgressWriteOutcome.UNCHANGED, progressDao.undoEpisodeWatch(source, "102", "home"))
        assertEquals(now, storedSeason("11").episodes[1].progress?.watchedAt)
        assertEquals(1, database.portableSnapshotDao().readSnapshot().seriesProgress.size)
    }

    @Test
    fun episodeAndBulkActionsEnforceTrackabilityTimestampAndSeasonIsolation() = runBlocking {
        storeRegularEpisodes()
        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "100",
            season("10", 0),
            listOf(episode("91", 1)),
            now
        )
        val original = now.minusSeconds(600)
        val bulk = now
        assertEquals(
            ProgressWriteOutcome.NOT_TRACKABLE,
            progressDao.markEpisodeWatched(MediaSource.TMDB, "103", today, bulk)
        )
        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, original)
        )
        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            progressDao.markSeasonWatched(MediaSource.TMDB, "11", today, bulk)
        )

        val regular = storedSeason("11")
        assertEquals(original, regular.episodes[0].progress?.watchedAt)
        assertEquals(bulk, regular.episodes[1].progress?.watchedAt)
        assertNull(regular.episodes[2].progress)
        assertNull(storedSeason("10").episodes[0].progress)

        progressDao.markSeasonWatched(MediaSource.TMDB, "10", today, bulk.plusSeconds(1))
        assertEquals(
            bulk.plusSeconds(1),
            storedSeason("10").episodes[0].progress?.watchedAt
        )
        progressDao.markSeasonUnwatched(MediaSource.TMDB, "11")
        assertTrue(
            storedSeason("11")
                .episodes.all { it.progress == null }
        )
        assertFalse(
            storedSeason("10")
                .episodes.all { it.progress == null }
        )
        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            progressDao.markEpisodeUnwatched(MediaSource.TMDB, "101")
        )
    }

    @Test
    fun previousEpisodesCatchUpSpansEarlierSeasonsAndSkipsSpecialsFutureAndWatchedRows() = runBlocking {
        storeRegularEpisodes()
        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "100",
            season("12", 2),
            listOf(episode("201", 1), episode("202", 2), episode("203", 3)),
            now
        )
        seriesDao.storeSeasonEpisodes(MediaSource.TMDB, "100", season("10", 0), listOf(episode("91", 1)), now)
        val original = now.minusSeconds(600)
        progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, original)

        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            progressDao.markPreviousEpisodesWatched(MediaSource.TMDB, "202", today, now)
        )

        val first = storedSeason("11")
        assertEquals(original, first.episodes[0].progress?.watchedAt)
        assertEquals(now, first.episodes[1].progress?.watchedAt)
        assertNull(first.episodes[2].progress)
        val second = storedSeason("12")
        assertEquals(now, second.episodes[0].progress?.watchedAt)
        assertNull(second.episodes[1].progress)
        assertNull(second.episodes[2].progress)
        assertNull(storedSeason("10").episodes[0].progress)
        assertEquals(
            ProgressWriteOutcome.NOT_TRACKABLE,
            progressDao.markPreviousEpisodesWatched(MediaSource.TMDB, "91", today, now)
        )
    }

    @Test
    fun movieProgressIsSeparateIdempotentAndSurvivesLibraryRemoval() = runBlocking {
        // "100" is only a series; identity includes the type, so there is no movie 100 to mark.
        assertEquals(
            ProgressWriteOutcome.NOT_FOUND,
            progressDao.markMovieWatched(MediaSource.TMDB, "100", now)
        )
        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            progressDao.markMovieWatched(MediaSource.TMDB, "200", now)
        )
        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            progressDao.markMovieWatched(MediaSource.TMDB, "200", now.plusSeconds(1))
        )
        val watchedDate = LocalDate.of(2026, 7, 12)
        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            progressDao.setMediaWatchedDate(MediaSource.TMDB, MediaType.MOVIE, "200", watchedDate, now)
        )
        val progress = progressDao.observeMovieProgress(MediaSource.TMDB, "200").first()
        assertEquals(now.plusSeconds(1), progress?.watchedAt)
        assertEquals(watchedDate, progress?.watchedDate)

        libraryDao.removeMembership(MediaSource.TMDB, MediaType.MOVIE, "200")
        assertEquals(now.plusSeconds(1), progressDao.observeMovieProgress(MediaSource.TMDB, "200").first()?.watchedAt)
        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            progressDao.markMovieUnwatched(MediaSource.TMDB, "200")
        )
        assertNull(progressDao.observeMovieProgress(MediaSource.TMDB, "200").first()?.watchedAt)
        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            progressDao.markMovieUnwatched(MediaSource.TMDB, "200")
        )
    }

    @Test
    fun serialStateOverridePersistsWithoutTouchingFavoriteOrEpisodeProgress() = runBlocking {
        storeRegularEpisodes()
        progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, now)
        libraryDao.updateFavoriteState(MediaSource.TMDB, MediaType.SERIES, "100", true)

        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            libraryDao.setSeriesAbandoned(MediaSource.TMDB, "100", true)
        )
        val abandoned = libraryDao.observeLibraryProgress(today).first().single { it.localMediaId == 1L }
        assertTrue(abandoned.isAbandoned)
        assertEquals(1, abandoned.watchedEpisodes)
        assertTrue(database.portableSnapshotDao().readSnapshot().media.single { it.localMediaId == 1L }.isFavorite)

        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            libraryDao.setSeriesAbandoned(MediaSource.TMDB, "100", false)
        )
        assertFalse(libraryDao.observeLibraryProgress(today).first().single { it.localMediaId == 1L }.isAbandoned)
    }

    @Test
    fun genuineCompletionCreatesMetadataAndUnwatchClearsIt() = runBlocking {
        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "100",
            season("11", 1),
            listOf(
                episode("101", 1, airDate = today),
                episode("102", 2, airDate = today),
                episode("103", 3, airDate = today.plusDays(1))
            ),
            now
        )
        progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, now)
        progressDao.markEpisodeWatched(MediaSource.TMDB, "102", today, now.plusSeconds(1))

        assertEquals(1, database.portableSnapshotDao().readSnapshot().seriesProgress.size)
        assertTrue(
            libraryDao.observeLibraryProgress(today).first().single {
                it.localMediaId == 1L
            }.hasSufficientCoverage
        )

        progressDao.markEpisodeUnwatched(MediaSource.TMDB, "101")

        assertTrue(database.portableSnapshotDao().readSnapshot().seriesProgress.isEmpty())
        val row = libraryDao.observeLibraryProgress(today).first().single { it.localMediaId == 1L }
        assertEquals(1, row.watchedEpisodes)
    }

    @Test
    fun incompleteSeriesCannotAcquireCompletionThroughDateEdits() = runBlocking {
        storeRegularEpisodes()

        assertEquals(
            ProgressWriteOutcome.INCOMPLETE,
            progressDao.setMediaWatchedDate(
                MediaSource.TMDB,
                MediaType.SERIES,
                "100",
                LocalDate.of(2026, 8, 1),
                now
            )
        )
        assertTrue(database.portableSnapshotDao().readSnapshot().seriesProgress.isEmpty())

        assertEquals(
            ProgressWriteOutcome.SUCCESS,
            progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, now)
        )
        assertEquals(
            ProgressWriteOutcome.INCOMPLETE,
            progressDao.setMediaWatchedDate(
                MediaSource.TMDB,
                MediaType.SERIES,
                "100",
                LocalDate.of(2026, 8, 1),
                now
            )
        )
        assertTrue(database.portableSnapshotDao().readSnapshot().seriesProgress.isEmpty())
    }

    @Test
    fun specialsOnlyProgressNeverCreatesSeriesCompletion() = runBlocking {
        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "100",
            season("10", 0),
            listOf(episode("special-1", 1)),
            now
        )

        progressDao.markEpisodeWatched(MediaSource.TMDB, "special-1", today, now)

        assertTrue(database.portableSnapshotDao().readSnapshot().seriesProgress.isEmpty())
        val row = libraryDao.observeLibraryProgress(today).first().single { it.localMediaId == 1L }
        assertEquals(0, row.watchedEpisodes)
        assertEquals(0, row.trackableEpisodes)
    }

    @Test
    fun completionEvidenceSurvivesClearingDateAndMissingRecordRejectsLaterSave() = runBlocking {
        storeRegularEpisodes()
        progressDao.markEpisodeWatched(MediaSource.TMDB, "101", today, now)
        progressDao.markEpisodeWatched(MediaSource.TMDB, "102", today, now.plusSeconds(1))
        val row = libraryDao.observeLibraryProgress(today).first().single { it.localMediaId == 1L }
        assertEquals(now.plusSeconds(1), row.seriesCompletedAt)
        assertNull(row.seriesWatchedDate)
        val repository = DefaultLibraryRepository(
            libraryDao,
            progressDao,
            database.ratingDao(),
            Clock.fixed(now, ZoneOffset.UTC),
            dateSource,
            kotlinx.coroutines.Dispatchers.Default,
            historyDatabase = database
        )
        val entry = (
            repository.observeEntry(
                com.cydoniancitizen.bingee.core.model.ExternalMediaRef(MediaSource.TMDB, "100"),
                MediaType.SERIES
            ).first() as AppResult.Success
            ).value
        assertEquals(now.plusSeconds(1), entry?.seriesCompletedAt)
        progressDao.setMediaWatchedDate(MediaSource.TMDB, MediaType.SERIES, "100", today, now)
        progressDao.setMediaWatchedDate(MediaSource.TMDB, MediaType.SERIES, "100", null, now)
        assertEquals(
            now.plusSeconds(1),
            libraryDao.observeLibraryProgress(today).first()
                .single { it.localMediaId == 1L }.seriesCompletedAt
        )
        progressDao.markEpisodeUnwatched(MediaSource.TMDB, "101")
        assertEquals(
            ProgressWriteOutcome.INCOMPLETE,
            progressDao.setMediaWatchedDate(MediaSource.TMDB, MediaType.SERIES, "100", today, now)
        )
        assertTrue(database.portableSnapshotDao().readSnapshot().seriesProgress.isEmpty())
        val rejected = repository.setWatchedDate(
            com.cydoniancitizen.bingee.core.model.ExternalMediaRef(MediaSource.TMDB, "100"),
            MediaType.SERIES,
            today
        )
        assertEquals(AppResult.Failure(com.cydoniancitizen.bingee.core.result.AppError.InvalidInput), rejected)
    }

    private suspend fun storedSeason(externalId: String) =
        seriesDao.observeSeriesSeasons(MediaSource.TMDB, "100").first().single { it.season.externalId == externalId }

    private suspend fun storeRegularEpisodes() {
        seriesDao.storeSeasonEpisodes(
            MediaSource.TMDB,
            "100",
            season("11", 1),
            listOf(
                episode("101", 1, airDate = today),
                episode("102", 2, airDate = null),
                episode("103", 3, airDate = today.plusDays(1))
            ),
            now
        )
    }

    private suspend fun addMedia(externalId: String, type: MediaType, title: String) {
        libraryDao.addToLibrary(
            MediaEntity(
                mediaType = type,
                title = title,
                originalTitle = null,
                overview = null,
                posterUrl = null,
                releaseDate = null,
                createdAt = now,
                metadataUpdatedAt = now
            ),
            MediaSource.TMDB,
            externalId,
            now
        )
    }

    private fun season(
        externalId: String,
        number: Int,
        name: String = if (number == 0) "Specials" else "Season $number"
    ) = SeasonEntity(
        localMediaId = 0,
        source = MediaSource.TMDB,
        externalId = externalId,
        seasonNumber = number,
        name = name,
        overview = null,
        posterUrl = null,
        airDate = null,
        episodeCount = 3,
        metadataUpdatedAt = now,
        episodesFetchedAt = null
    )

    private fun episode(
        externalId: String,
        number: Int,
        title: String = "Episode $number",
        airDate: LocalDate? = today
    ) = EpisodeEntity(
        localSeasonId = 0,
        source = MediaSource.TMDB,
        externalId = externalId,
        episodeNumber = number,
        title = title,
        overview = null,
        airDate = airDate,
        runtimeMinutes = 45,
        stillUrl = null,
        metadataUpdatedAt = now
    )
}
