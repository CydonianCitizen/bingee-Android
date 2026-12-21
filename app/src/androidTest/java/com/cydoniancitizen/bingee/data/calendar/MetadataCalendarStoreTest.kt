package com.cydoniancitizen.bingee.data.calendar

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cydoniancitizen.bingee.core.model.Episode
import com.cydoniancitizen.bingee.core.model.ExternalMediaRef
import com.cydoniancitizen.bingee.core.model.MediaDetails
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.core.model.Season
import com.cydoniancitizen.bingee.core.result.AppResult
import com.cydoniancitizen.bingee.data.library.local.BingeeDatabase
import com.cydoniancitizen.bingee.data.library.local.ProgressWriteOutcome
import com.cydoniancitizen.bingee.data.library.toDomain
import com.cydoniancitizen.bingee.data.tmdb.series.TmdbSeasonPayload
import com.cydoniancitizen.bingee.testutil.TestCalendarDateSource
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MetadataCalendarStoreTest {
    private lateinit var database: BingeeDatabase
    private lateinit var store: RoomMetadataCalendarStore
    private val now = Instant.parse("2026-08-03T12:00:00Z")
    private val movieRef = ref("movie")
    private val seriesRef = ref("series")
    private val seasonRef = ref("season")

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val databaseName = "calendar-${UUID.randomUUID()}.db"
    private val today = LocalDate.of(2026, 8, 3)

    @Before
    fun createDatabase() {
        database = Room.databaseBuilder(context, BingeeDatabase::class.java, databaseName).build()
        store = RoomMetadataCalendarStore(
            database,
            database.detailsDao(),
            database.seriesDao(),
            database.releaseEventDao(),
            ReleaseEventProjector(),
            TestCalendarDateSource(today)
        )
    }

    @After
    fun closeDatabase() {
        database.close()
        context.deleteDatabase(databaseName)
    }

    @Test
    fun metadataWritesProjectMovieSeasonAndEpisodeEvents() = runBlocking {
        store.storeDetails(movieRef, movie("Film", LocalDate.of(2026, 8, 4)), emptyList(), now, "en-US")
        val season = season(LocalDate.of(2026, 8, 5))
        store.storeDetails(seriesRef, series("Show"), listOf(season), now, "en-US")
        store.storeSeason(
            seriesRef,
            TmdbSeasonPayload(
                season,
                listOf(episode(LocalDate.of(2026, 8, 6)))
            ),
            now
        )

        assertEquals(3, count("release_events"))
    }

    @Test
    fun cachedTextRecordsTheLanguageItWasRequestedIn() = runBlocking {
        val season = season(LocalDate.of(2026, 8, 5))
        store.storeDetails(seriesRef, series("Serie"), listOf(season), now, "it-IT")
        store.storeSeason(
            seriesRef,
            TmdbSeasonPayload(season, listOf(episode(LocalDate.of(2026, 8, 6))), language = "it-IT"),
            now
        )
        assertEquals("it-IT", text("SELECT language FROM media_details LIMIT 1"))
        assertEquals("it-IT", text("SELECT episodes_language FROM seasons LIMIT 1"))

        // A later summary refresh records its own language but leaves the cached episodes' language alone.
        store.storeDetails(seriesRef, series("Series"), listOf(season), now.plusSeconds(1), "en-US")
        assertEquals("en-US", text("SELECT language FROM media_details LIMIT 1"))
        assertEquals("it-IT", text("SELECT episodes_language FROM seasons LIMIT 1"))
    }

    @Test
    fun failedEventProjectionRollsBackRelatedMetadataWriteAndPreservesOldEvent() = runBlocking {
        store.storeDetails(movieRef, movie("Old", LocalDate.of(2026, 8, 4)), emptyList(), now, "en-US")

        runCatching {
            store.storeDetails(
                movieRef,
                movie("New", LocalDate.of(2026, 8, 8), externalRef = ref("different")),
                emptyList(),
                now.plusSeconds(1),
                "en-US"
            )
        }

        assertEquals("Old", text("SELECT title FROM media_entries LIMIT 1"))
        assertEquals("2026-08-04", text("SELECT event_date FROM release_events LIMIT 1"))
        assertEquals(1, count("release_events"))
    }

    @Test
    fun episodeDateRefreshPreservesRatingProgressAndMembership() = runBlocking {
        val season = season(LocalDate.of(2026, 8, 5))
        store.storeDetails(seriesRef, series("Show"), listOf(season), now, "en-US")
        store.storeSeason(
            seriesRef,
            TmdbSeasonPayload(season, listOf(episode(LocalDate.of(2026, 8, 6)))),
            now
        )
        val mediaId = long("SELECT local_media_id FROM media_entries LIMIT 1")
        val episodeId = long("SELECT local_episode_id FROM episodes LIMIT 1")
        sql("INSERT INTO library_entries(local_media_id, added_at) VALUES($mediaId, '2026-08-03T12:00:00Z')")
        sql(
            "INSERT INTO media_ratings(local_media_id, rating_value, rated_at, updated_at) " +
                "VALUES($mediaId, 8, '2026-08-03T12:00:00Z', '2026-08-03T12:00:00Z')"
        )
        sql(
            "INSERT INTO episode_watch_progress(local_episode_id, watched_at) " +
                "VALUES($episodeId, '2026-08-03T12:00:00Z')"
        )
        sql("UPDATE media_entries SET is_favorite = 1 WHERE local_media_id = $mediaId")

        store.storeDetails(seriesRef, series("Refreshed"), listOf(season), now.plusSeconds(1), "en-US")

        store.storeSeason(
            seriesRef,
            TmdbSeasonPayload(season, listOf(episode(LocalDate.of(2026, 8, 7)))),
            now.plusSeconds(1)
        )

        assertEquals("2026-08-07", text("SELECT event_date FROM release_events WHERE subject_type = 'EPISODE'"))
        assertEquals(1, count("release_events", "subject_type = 'EPISODE'"))
        assertEquals(1, count("media_ratings"))
        assertEquals(1, count("episode_watch_progress"))
        assertEquals(1, count("library_entries"))
        assertEquals("1", text("SELECT is_favorite FROM media_entries WHERE local_media_id = $mediaId"))
    }

    @Test
    fun localRepositoryMapsActiveRowsAndPersistsSuccessfulRefreshState() = runBlocking {
        store.storeDetails(movieRef, movie("Film", LocalDate.of(2026, 8, 4)), emptyList(), now, "en-US")
        val mediaId = long("SELECT local_media_id FROM media_entries LIMIT 1")
        sql("INSERT INTO library_entries(local_media_id, added_at) VALUES($mediaId, '2026-08-03T12:00:00Z')")
        val repository = DefaultReleaseCalendarRepository(
            database.releaseEventDao(),
            Clock.fixed(now, ZoneOffset.UTC)
        )

        val events = repository.observeEvents(LocalDate.of(2026, 7, 27)).first()
        assertTrue(events is AppResult.Success)
        assertEquals(1, (events as AppResult.Success).value.size)
        assertEquals(movieRef, events.value.single().mediaRef)
        assertTrue(repository.markRefreshSuccessful(now) is AppResult.Success)
        assertEquals(now, (repository.observeLastSuccessfulRefresh().first() as AppResult.Success).value)
    }

    @Test
    fun replacingSeasonOrEpisodeExternalIdDeletesOrphanedReleaseEvents() = runBlocking {
        val firstSeason =
            Season(seriesRef, ref("season-old"), 1, "Season 1", airDate = LocalDate.of(2026, 8, 5), episodeCount = 1)
        val firstEpisode =
            Episode(seriesRef, ref("season-old"), ref("ep-old"), 1, 1, "Ep 1", airDate = LocalDate.of(2026, 8, 6))
        store.storeDetails(seriesRef, series("Show"), listOf(firstSeason), now, "en-US")
        store.storeSeason(seriesRef, TmdbSeasonPayload(firstSeason, listOf(firstEpisode)), now)
        assertEquals(2, count("release_events"))

        val nextSeason = firstSeason.copy(externalRef = ref("season-new"))
        val nextEpisode = firstEpisode.copy(seasonRef = ref("season-new"), externalRef = ref("ep-new"))
        store.storeDetails(seriesRef, series("Show"), listOf(nextSeason), now.plusSeconds(60), "en-US")
        store.storeSeason(seriesRef, TmdbSeasonPayload(nextSeason, listOf(nextEpisode)), now.plusSeconds(60))

        assertEquals(2, count("release_events"))
        assertEquals(0, count("release_events", "subject_external_id IN ('season-old', 'ep-old')"))
    }

    @Test
    fun newAiredEpisodeReopensAutomaticallyCompletedSeries() = runBlocking {
        verifyRefreshAndCatchUp(personalDate = null)
    }

    @Test
    fun personalCompletionDateSurvivesNewEpisodeAndDatabaseReopen() = runBlocking {
        verifyRefreshAndCatchUp(personalDate = today.minusDays(3))
    }

    private suspend fun verifyRefreshAndCatchUp(personalDate: LocalDate?) {
        val seasonOne = Season(seriesRef, ref("s1"), 1, "Season 1", episodeCount = 1)
        val epOne = Episode(seriesRef, ref("s1"), ref("e1"), 1, 1, "Ep 1", airDate = today.minusDays(5))
        val firstCompletion = now.minusSeconds(86400)
        store.storeDetails(seriesRef, series("Show"), listOf(seasonOne), firstCompletion, "en-US")
        store.storeSeason(seriesRef, TmdbSeasonPayload(seasonOne, listOf(epOne)), firstCompletion)
        database.watchProgressDao().markEpisodeWatched(MediaSource.TMDB, "e1", today.minusDays(1), firstCompletion)

        suspend fun edit(date: LocalDate?) = database.watchProgressDao()
            .setMediaWatchedDate(MediaSource.TMDB, MediaType.SERIES, "series", date, now, today)

        if (personalDate != null) assertEquals(ProgressWriteOutcome.SUCCESS, edit(personalDate))

        suspend fun assertSeries(complete: Boolean) {
            val dao = database.libraryDao()
            val progress = dao.observeLibraryProgress(today).first().single()
            val viewing = dao.observePersonalViewing().first().single().toDomain(currentProgress = progress)
            assertEquals(complete, viewing.isCompletedTitle)
            assertEquals(firstCompletion, viewing.seriesCompletedAt)
            assertEquals(personalDate, viewing.watchedDate)
            assertEquals(personalDate, progress.seriesWatchedDate)
        }

        assertSeries(complete = true)
        val updatedSeason = seasonOne.copy(episodeCount = 2)
        val epTwo = epOne.copy(externalRef = ref("e2"), episodeNumber = 2, airDate = today)
        store.storeDetails(seriesRef, series("Show"), listOf(updatedSeason), now, "en-US")
        assertSeries(complete = false)
        val payload = TmdbSeasonPayload(updatedSeason, listOf(epOne, epTwo))
        repeat(2) {
            store.storeSeason(seriesRef, payload, now.plusSeconds(it.toLong()))
            assertSeries(complete = false)
        }
        assertEquals(ProgressWriteOutcome.INCOMPLETE, edit(today))
        database.close()
        createDatabase()
        assertSeries(complete = false)
        database.watchProgressDao().markEpisodeWatched(MediaSource.TMDB, "e2", today, now.plusSeconds(60))
        store.storeSeason(seriesRef, payload, now.plusSeconds(120))
        assertSeries(complete = true)
        assertEquals(ProgressWriteOutcome.SUCCESS, edit(today))
    }

    private fun movie(title: String, date: LocalDate?, externalRef: ExternalMediaRef = movieRef) = MediaDetails(
        externalRef = externalRef,
        mediaType = MediaType.MOVIE,
        title = title,
        releaseDate = date
    )

    private fun series(title: String) = MediaDetails(
        externalRef = seriesRef,
        mediaType = MediaType.SERIES,
        title = title
    )

    private fun season(date: LocalDate?) = Season(
        seriesRef = seriesRef,
        externalRef = seasonRef,
        seasonNumber = 0,
        name = "Specials",
        airDate = date,
        episodeCount = 1
    )

    private fun episode(date: LocalDate?) = Episode(
        seriesRef = seriesRef,
        seasonRef = seasonRef,
        externalRef = ref("episode"),
        seasonNumber = 0,
        episodeNumber = 1,
        title = "Episode",
        airDate = date
    )

    private fun ref(id: String) = ExternalMediaRef(MediaSource.TMDB, id)

    private fun sql(statement: String) = database.openHelper.writableDatabase.execSQL(statement)

    private fun count(table: String, where: String? = null): Int = database.openHelper.writableDatabase.query(
        "SELECT COUNT(*) FROM $table" + where?.let { " WHERE $it" }.orEmpty()
    ).use {
        it.moveToFirst()
        it.getInt(0)
    }

    private fun text(statement: String): String = database.openHelper.writableDatabase.query(statement).use {
        it.moveToFirst()
        it.getString(0)
    }

    private fun long(statement: String): Long = database.openHelper.writableDatabase.query(statement).use {
        it.moveToFirst()
        it.getLong(0)
    }
}
