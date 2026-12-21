package com.cydoniancitizen.bingee.data.importexport

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.data.library.local.BingeeDatabase
import com.cydoniancitizen.bingee.data.library.local.EpisodeEntity
import com.cydoniancitizen.bingee.data.library.local.EpisodeWatchProgressEntity
import com.cydoniancitizen.bingee.data.library.local.ExternalRefEntity
import com.cydoniancitizen.bingee.data.library.local.LibraryMembershipEntity
import com.cydoniancitizen.bingee.data.library.local.MediaEntity
import com.cydoniancitizen.bingee.data.library.local.MediaRatingEntity
import com.cydoniancitizen.bingee.data.library.local.MovieWatchProgressEntity
import com.cydoniancitizen.bingee.data.library.local.SeasonEntity
import com.cydoniancitizen.bingee.data.library.local.SeriesStateOverrideEntity
import com.cydoniancitizen.bingee.data.library.local.SeriesWatchProgressEntity
import com.cydoniancitizen.bingee.data.settings.DataStoreReleaseNotificationPreferences
import com.cydoniancitizen.bingee.data.settings.PortableUserPreferencesStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.time.Instant
import java.time.LocalDate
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
class BackupDataStoreV4Test {
    private lateinit var context: Context
    private lateinit var database: BingeeDatabase
    private lateinit var store: BackupDataStore
    private val exportedAt = Instant.parse("2026-08-04T10:00:00Z")
    private val today = LocalDate.of(2026, 8, 18)
    private val now = Instant.parse("2026-08-18T12:00:00Z")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, BingeeDatabase::class.java).build()
        store = BackupDataStore(
            database,
            database.portableSnapshotDao(),
            database.releaseEventDao(),
            DataStoreReleaseNotificationPreferences(context, database, database.portableSnapshotDao()),
            PortableUserPreferencesStore(context, database, database.portableSnapshotDao()),
            RestoreGeneration()
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun exportsFullPersonalDataUnionWithMissingTmdbMetadataAndLeavesDatabaseUnchanged() = runBlocking {
        val dao = database.portableSnapshotDao()

        // 1. Movie in library with same TMDB ID as a series, release_year only (no release_date), full personal state.
        val movie1Id = dao.insertMedia(
            MediaEntity(
                mediaType = MediaType.MOVIE,
                title = "Luce 東京",
                originalTitle = "Ignored Original",
                overview = "Ignored overview",
                posterUrl = "https://image.tmdb.org/t/p/w342/ignored.jpg",
                releaseDate = null,
                releaseYear = 2025,
                createdAt = exportedAt,
                metadataUpdatedAt = exportedAt,
                isFavorite = true,
                favoriteAddedAt = Instant.parse("2026-02-01T10:00:00.123456789Z")
            )
        )
        dao.insertExternalRef(ExternalRefEntity(movie1Id, MediaSource.TMDB, MediaType.MOVIE, "01399"))
        dao.insertMembership(LibraryMembershipEntity(movie1Id, Instant.parse("2026-01-01T00:00:00Z")))
        dao.insertMovieProgress(
            MovieWatchProgressEntity(movie1Id, Instant.parse("2026-03-01T20:00:00Z"), LocalDate.of(2026, 2, 28))
        )
        dao.insertRating(
            MediaRatingEntity(
                movie1Id,
                9,
                Instant.parse("2026-03-02T00:00:00Z"),
                Instant.parse("2026-04-02T00:00:00Z")
            )
        )

        // 2. Out-of-library legacy favorite movie (no favoriteAddedAt, no library entry, no year).
        val movie2Id = dao.insertMedia(
            MediaEntity(
                mediaType = MediaType.MOVIE,
                title = "Legacy Favorite Outside Library",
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
        dao.insertExternalRef(ExternalRefEntity(movie2Id, MediaSource.TMDB, MediaType.MOVIE, "600"))

        // 3. Cache-only movie (must NOT be exported).
        val cacheMovieId = dao.insertMedia(
            MediaEntity(
                mediaType = MediaType.MOVIE,
                title = "Cache Only Movie",
                originalTitle = null,
                overview = null,
                posterUrl = null,
                releaseDate = LocalDate.of(2020, 1, 1),
                createdAt = exportedAt,
                metadataUpdatedAt = exportedAt
            )
        )
        dao.insertExternalRef(ExternalRefEntity(cacheMovieId, MediaSource.TMDB, MediaType.MOVIE, "9999"))

        // 4. Series with SAME TMDB ID (1399), missing TMDB metadata (season externalId = null, episode title = null),
        //    abandoned, explicitly completed, rated, and watched Season 0 special + Season 1 episode + unwatched episode.
        val series1Id = dao.insertMedia(
            MediaEntity(
                mediaType = MediaType.SERIES,
                title = "Series Missing Metadata",
                originalTitle = null,
                overview = null,
                posterUrl = null,
                releaseDate = LocalDate.of(2024, 5, 10),
                createdAt = exportedAt,
                metadataUpdatedAt = exportedAt
            )
        )
        dao.insertExternalRef(ExternalRefEntity(series1Id, MediaSource.TMDB, MediaType.SERIES, "1399"))
        dao.insertMembership(LibraryMembershipEntity(series1Id, Instant.parse("2026-01-05T00:00:00Z")))
        dao.insertSeriesProgress(
            SeriesWatchProgressEntity(
                series1Id,
                watchedDate = LocalDate.of(2026, 7, 15),
                completedAt = Instant.parse("2026-07-16T08:00:00Z")
            )
        )
        dao.insertSeriesStateOverride(SeriesStateOverrideEntity(series1Id, isAbandoned = true))
        dao.insertRating(
            MediaRatingEntity(
                series1Id,
                8,
                Instant.parse("2026-05-01T00:00:00Z"),
                Instant.parse("2026-05-01T00:00:00Z")
            )
        )
        val s0 = dao.insertSeason(
            SeasonEntity(
                localMediaId = series1Id,
                source = MediaSource.TMDB,
                externalId = null, // Missing TMDB season metadata!
                seasonNumber = 0,
                name = null,
                overview = null,
                posterUrl = null,
                airDate = null,
                episodeCount = 0,
                metadataUpdatedAt = exportedAt,
                episodesFetchedAt = null
            )
        )
        val epSpecial = dao.insertEpisode(
            EpisodeEntity(
                localSeasonId = s0,
                source = MediaSource.TMDB,
                externalId = "20001",
                episodeNumber = 1,
                title = null, // Missing TMDB episode title!
                overview = null,
                airDate = null,
                runtimeMinutes = null,
                stillUrl = null,
                metadataUpdatedAt = exportedAt
            )
        )
        dao.insertEpisodeProgress(EpisodeWatchProgressEntity(epSpecial, Instant.parse("2026-06-01T10:00:00.500Z")))
        val epUnwatched = dao.insertEpisode(
            EpisodeEntity(
                localSeasonId = s0,
                source = MediaSource.TMDB,
                externalId = "20002",
                episodeNumber = 2,
                title = null,
                overview = null,
                airDate = null,
                runtimeMinutes = null,
                stillUrl = null,
                metadataUpdatedAt = exportedAt
            )
        )
        assertTrue(epUnwatched > 0)

        // 5. Out-of-library series whose ONLY personal datum is one watched episode.
        val series2Id = dao.insertMedia(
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
        dao.insertExternalRef(ExternalRefEntity(series2Id, MediaSource.TMDB, MediaType.SERIES, "202"))
        val s1 = dao.insertSeason(
            SeasonEntity(
                localMediaId = series2Id,
                source = MediaSource.TMDB,
                externalId = null,
                seasonNumber = 1,
                name = null,
                overview = null,
                posterUrl = null,
                airDate = null,
                episodeCount = 0,
                metadataUpdatedAt = exportedAt,
                episodesFetchedAt = null
            )
        )
        val epOutOfLib = dao.insertEpisode(
            EpisodeEntity(
                localSeasonId = s1,
                source = MediaSource.TMDB,
                externalId = "30001",
                episodeNumber = 3,
                title = null,
                overview = null,
                airDate = null,
                runtimeMinutes = null,
                stillUrl = null,
                metadataUpdatedAt = exportedAt
            )
        )
        dao.insertEpisodeProgress(EpisodeWatchProgressEntity(epOutOfLib, Instant.parse("2026-06-02T11:00:00Z")))

        // 6. Cache-only series (must NOT be exported).
        val cacheSeriesId = dao.insertMedia(
            MediaEntity(
                mediaType = MediaType.SERIES,
                title = "Cache Only Series",
                originalTitle = null,
                overview = null,
                posterUrl = null,
                releaseDate = null,
                createdAt = exportedAt,
                metadataUpdatedAt = exportedAt
            )
        )
        dao.insertExternalRef(ExternalRefEntity(cacheSeriesId, MediaSource.TMDB, MediaType.SERIES, "8888"))

        val beforeSnapshot = dao.readSnapshot()
        val output = ByteArrayOutputStream()
        val exportedPreview = store.exportV4ToStream(exportedAt, output)
        val afterSnapshot = dao.readSnapshot()

        // Export must NOT mutate any Room rows (including leading-zero externalId "01399").
        assertEquals(beforeSnapshot, afterSnapshot)

        val bytes = output.toByteArray()
        val movies = mutableListOf<BackupV4Movie>()
        val series = mutableListOf<BackupV4Series>()
        val collector = object : BackupV4RecordVisitor {
            private val headers = mutableListOf<BackupV4SeriesHeader>()
            private val epsByIndex = mutableMapOf<Int, MutableList<BackupV4WatchedEpisode>>()

            override fun onMovie(movie: BackupV4Movie) {
                movies.add(movie)
            }

            override fun onSeriesHeader(seriesIndex: Int, series: BackupV4SeriesHeader) {
                headers.add(series)
                epsByIndex[seriesIndex] = mutableListOf()
            }

            override fun onWatchedEpisode(seriesIndex: Int, seriesTmdbId: Long, episode: BackupV4WatchedEpisode) {
                epsByIndex.getValue(seriesIndex).add(episode)
            }

            override fun onSeriesEpisodesEnd(seriesIndex: Int, seriesTmdbId: Long, watchedEpisodeCount: Int) {
                series.add(BackupV4Series(headers[seriesIndex], epsByIndex.getValue(seriesIndex)))
            }
        }

        val decoded = BackupV4JsonDecoder.decode(bytes, today, now, visitor = collector) as BackupV4DecodeResult.Success
        assertEquals(exportedPreview, decoded.preview)
        assertEquals(2, movies.size)
        assertEquals(2, series.size)

        // Movie 1399 canonicalized from "01399"
        val m1 = movies[0]
        assertEquals(1399L, m1.tmdbId)
        assertEquals("Luce 東京", m1.title)
        assertEquals(2025, m1.year)
        assertEquals(Instant.parse("2026-01-01T00:00:00Z"), m1.addedAt)
        assertTrue(m1.favorite)
        assertEquals(Instant.parse("2026-02-01T10:00:00.123456789Z"), m1.favoriteAddedAt)
        assertEquals(LocalDate.of(2026, 2, 28), m1.watchedDate)
        assertEquals(9, m1.rating?.value)

        // Movie 600 legacy favorite outside library
        val m2 = movies[1]
        assertEquals(600L, m2.tmdbId)
        assertNull(m2.addedAt)
        assertTrue(m2.favorite)
        assertNull(m2.favoriteAddedAt)

        // Series 1399 (same TMDB ID as Movie 1399!) with missing metadata & only watched episode included
        val sFirst = series[0]
        assertEquals(1399L, sFirst.header.tmdbId)
        assertEquals(2024, sFirst.header.year)
        assertTrue(sFirst.header.abandoned)
        assertEquals(LocalDate.of(2026, 7, 15), sFirst.header.watchedDate)
        assertEquals(1, sFirst.watchedEpisodes.size)
        assertEquals(20001L, sFirst.watchedEpisodes.single().tmdbId)
        assertEquals(0, sFirst.watchedEpisodes.single().season)
        assertEquals(1, sFirst.watchedEpisodes.single().episode)

        // Out-of-library series 202
        val sSecond = series[1]
        assertEquals(202L, sSecond.header.tmdbId)
        assertNull(sSecond.header.addedAt)
        assertEquals(1, sSecond.watchedEpisodes.size)
        assertEquals(30001L, sSecond.watchedEpisodes.single().tmdbId)
        assertEquals(3, sSecond.watchedEpisodes.single().episode)
    }

    @Test
    fun paginatesAcrossMultipleMediaAndEpisodeBatchesAndCopiesViaGatewayOutsideRoomTransaction() = runBlocking {
        val movieCount = 620 // > V4_MOVIE_BATCH_SIZE (500)
        val seriesCount = 280 // > V4_SERIES_BATCH_SIZE (250)
        val heavySeriesEpisodes = 1_250 // > V4_EPISODE_BATCH_SIZE (1000) on a single series

        val dao = database.portableSnapshotDao()
        database.withTransaction {
            for (i in 1..movieCount) {
                val id = dao.insertMedia(
                    MediaEntity(
                        mediaType = MediaType.MOVIE,
                        title = "Movie $i",
                        originalTitle = null,
                        overview = null,
                        posterUrl = null,
                        releaseDate = null,
                        releaseYear = 2000 + (i % 25),
                        createdAt = exportedAt,
                        metadataUpdatedAt = exportedAt
                    )
                )
                dao.insertExternalRef(ExternalRefEntity(id, MediaSource.TMDB, MediaType.MOVIE, i.toString()))
                dao.insertMembership(LibraryMembershipEntity(id, exportedAt))
            }
            var epGlobal = 1L
            for (s in 1..seriesCount) {
                val id = dao.insertMedia(
                    MediaEntity(
                        mediaType = MediaType.SERIES,
                        title = "Series $s",
                        originalTitle = null,
                        overview = null,
                        posterUrl = null,
                        releaseDate = null,
                        releaseYear = 2010,
                        createdAt = exportedAt,
                        metadataUpdatedAt = exportedAt
                    )
                )
                dao.insertExternalRef(ExternalRefEntity(id, MediaSource.TMDB, MediaType.SERIES, s.toString()))
                dao.insertMembership(LibraryMembershipEntity(id, exportedAt))
                val count = if (s == 1) heavySeriesEpisodes else 3
                val seasonId = dao.insertSeason(
                    SeasonEntity(
                        localMediaId = id,
                        source = MediaSource.TMDB,
                        externalId = null,
                        seasonNumber = 1,
                        name = null,
                        overview = null,
                        posterUrl = null,
                        airDate = null,
                        episodeCount = 0,
                        metadataUpdatedAt = exportedAt,
                        episodesFetchedAt = null
                    )
                )
                for (e in 1..count) {
                    val epId = dao.insertEpisode(
                        EpisodeEntity(
                            localSeasonId = seasonId,
                            source = MediaSource.TMDB,
                            externalId = (epGlobal++).toString(),
                            episodeNumber = e,
                            title = null,
                            overview = null,
                            airDate = null,
                            runtimeMinutes = null,
                            stillUrl = null,
                            metadataUpdatedAt = exportedAt
                        )
                    )
                    dao.insertEpisodeProgress(EpisodeWatchProgressEntity(epId, exportedAt))
                }
            }
        }

        val shareStore = BackupShareFileStore(context)
        val gateway = BackupFileGateway(context, shareStore)
        val tempFile = shareStore.createStreaming { file ->
            // Room transaction runs strictly inside exportV4ToFile and closes before returning.
            store.exportV4ToFile(exportedAt, file)
        }
        val destFile = File(context.cacheDir, "v4-saf-copy-test.json")
        try {
            assertFalse("Room transaction must not remain open before SAF write", database.inTransaction())
            val writeFailure = gateway.writeFromFile(Uri.fromFile(destFile), tempFile)
            assertNull(writeFailure)
            assertEquals(tempFile.length(), destFile.length())

            val inspected = gateway.inspect(Uri.fromFile(destFile), today, now, currentLibraryCount = 900)
            assertTrue(inspected is BackupInspectResult.V4)
            val preview = (inspected as BackupInspectResult.V4).preview
            assertEquals(movieCount, preview.movieCount)
            assertEquals(seriesCount, preview.seriesCount)
            assertEquals(heavySeriesEpisodes + (seriesCount - 1) * 3, preview.watchedEpisodeCount)
            assertEquals(900, preview.currentLibraryCount)
        } finally {
            tempFile.delete()
            destFile.delete()
        }
    }

    @Test
    fun artBenchmarkCodecD1ThroughD5AndRoomExportD2() = runBlocking {
        // 1. Measure real Room v11 keyset-paginated streaming export on ART for D2 (1,000 titles, 20,000 known, 12,000 watched).
        val dao = database.portableSnapshotDao()
        val roomSeedStart = System.nanoTime()
        database.withTransaction {
            for (i in 1..600) {
                val id = dao.insertMedia(
                    MediaEntity(
                        mediaType = MediaType.MOVIE,
                        title = "ART Movie $i",
                        originalTitle = null,
                        overview = null,
                        posterUrl = null,
                        releaseDate = null,
                        releaseYear = 2000 + (i % 26),
                        createdAt = exportedAt,
                        metadataUpdatedAt = exportedAt,
                        isFavorite = i % 5 == 0
                    )
                )
                dao.insertExternalRef(ExternalRefEntity(id, MediaSource.TMDB, MediaType.MOVIE, i.toString()))
                dao.insertMembership(LibraryMembershipEntity(id, exportedAt))
                if (i % 2 == 0) dao.insertMovieProgress(MovieWatchProgressEntity(id, exportedAt))
            }
            var epExternalId = 1L
            for (s in 1..400) {
                val id = dao.insertMedia(
                    MediaEntity(
                        mediaType = MediaType.SERIES,
                        title = "ART Series $s",
                        originalTitle = null,
                        overview = null,
                        posterUrl = null,
                        releaseDate = null,
                        releaseYear = 2010 + (s % 16),
                        createdAt = exportedAt,
                        metadataUpdatedAt = exportedAt
                    )
                )
                dao.insertExternalRef(ExternalRefEntity(id, MediaSource.TMDB, MediaType.SERIES, s.toString()))
                dao.insertMembership(LibraryMembershipEntity(id, exportedAt))
                for (seasonNum in 1..5) {
                    val seasonId = dao.insertSeason(
                        SeasonEntity(
                            localMediaId = id,
                            source = MediaSource.TMDB,
                            externalId = null,
                            seasonNumber = seasonNum,
                            name = null,
                            overview = null,
                            posterUrl = null,
                            airDate = null,
                            episodeCount = 10,
                            metadataUpdatedAt = exportedAt,
                            episodesFetchedAt = null
                        )
                    )
                    for (epNum in 1..10) {
                        val epId = dao.insertEpisode(
                            EpisodeEntity(
                                localSeasonId = seasonId,
                                source = MediaSource.TMDB,
                                externalId = (epExternalId++).toString(),
                                episodeNumber = epNum,
                                title = null,
                                overview = null,
                                airDate = null,
                                runtimeMinutes = null,
                                stillUrl = null,
                                metadataUpdatedAt = exportedAt
                            )
                        )
                        if (seasonNum <= 3) {
                            dao.insertEpisodeProgress(EpisodeWatchProgressEntity(epId, exportedAt))
                        }
                    }
                }
            }
        }
        val roomSeedMs = (System.nanoTime() - roomSeedStart) / 1_000_000.0
        val roomExportFile = File(context.cacheDir, "art-room-d2-v4.json")
        try {
            val encBefore = usedHeapMiB()
            val exportStart = System.nanoTime()
            val roomPreview = store.exportV4ToFile(exportedAt, roomExportFile)
            val exportMs = (System.nanoTime() - exportStart) / 1_000_000.0
            val encAfter = instantHeapMiB()

            val decBefore = usedHeapMiB()
            val decodeStart = System.nanoTime()
            val decoded = FileInputStream(roomExportFile).use { BackupV4JsonDecoder.decode(it, today, now) }
            val decodeMs = (System.nanoTime() - decodeStart) / 1_000_000.0
            val decAfter = instantHeapMiB()

            assertTrue(decoded is BackupV4DecodeResult.Success)
            assertEquals(roomPreview, (decoded as BackupV4DecodeResult.Success).preview)
            assertEquals(12_000, roomPreview.watchedEpisodeCount)
            Log.i(
                "V4_ART_BENCH",
                "ROOM_D2 | titles=1000 | knownEp=20000 | watchedEp=12000 | bytes=${roomExportFile.length()} | " +
                    "seedMs=${"%.1f".format(roomSeedMs)} | exportMs=${"%.1f".format(exportMs)} | " +
                    "decodeMs=${"%.1f".format(decodeMs)} | " +
                    "expHeapMiB=${"%.1f".format(encAfter)} (base ${"%.1f".format(encBefore)}) | " +
                    "decHeapMiB=${"%.1f".format(decAfter)} (base ${"%.1f".format(decBefore)})"
            )
        } finally {
            roomExportFile.delete()
        }

        // 2. Measure streaming v4 codec on real ART across D1, D3, D5, and D5-100%.
        val codecProfiles = listOf(
            Triple("D1", 60 to 40, 30),
            Triple("D3", 3_000 to 2_000, 30),
            Triple("D5", 30_000 to 20_000, 30),
            Triple("D5-100%", 30_000 to 20_000, 50)
        )
        for ((name, counts, watchedPerSeries) in codecProfiles) {
            val (movieCount, seriesCount) = counts
            val file = File(context.cacheDir, "art-codec-$name.json")
            try {
                val encBase = usedHeapMiB()
                var encPeak = encBase
                val encStart = System.nanoTime()
                val written = FileOutputStream(file).use { fos ->
                    BackupV4JsonWriter.open(fos, exportedAt).use { w ->
                        w.beginMovies()
                        for (i in 1..movieCount) {
                            w.writeMovie(
                                BackupV4Movie(
                                    tmdbId = i.toLong(),
                                    title = "Movie Title $i",
                                    year = 1970 + (i % 56),
                                    addedAt = exportedAt,
                                    favorite = i % 5 == 0,
                                    watchedAt = if (i % 2 == 0) exportedAt else null
                                )
                            )
                        }
                        w.endMovies()
                        w.beginSeriesList()
                        var epId = 1L
                        for (s in 1..seriesCount) {
                            w.beginSeries(
                                BackupV4SeriesHeader(
                                    tmdbId = s.toLong(),
                                    title = "Series Title $s",
                                    year = 1980 + (s % 46),
                                    addedAt = exportedAt
                                )
                            )
                            for (e in 0 until watchedPerSeries) {
                                w.writeWatchedEpisode(
                                    BackupV4WatchedEpisode(
                                        tmdbId = epId++,
                                        season = (e / 10) + 1,
                                        episode = (e % 10) + 1,
                                        watchedAt = exportedAt
                                    )
                                )
                            }
                            w.endSeries()
                            if (s % 2_000 == 0) encPeak = maxOf(encPeak, instantHeapMiB())
                        }
                        w.endSeriesList()
                        val done = w.finish()
                        encPeak = maxOf(encPeak, instantHeapMiB())
                        done
                    }
                }
                val encMs = (System.nanoTime() - encStart) / 1_000_000.0

                val decBase = usedHeapMiB()
                var decPeak = decBase
                val sampler = Thread {
                    while (!Thread.currentThread().isInterrupted) {
                        val s = instantHeapMiB()
                        if (s > decPeak) decPeak = s
                        try {
                            Thread.sleep(5)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }.apply { isDaemon = true }
                sampler.start()
                val decStart = System.nanoTime()
                val decoded = try {
                    FileInputStream(file).use { BackupV4JsonDecoder.decode(it, today, now) }
                } finally {
                    decPeak = maxOf(decPeak, instantHeapMiB())
                    sampler.interrupt()
                    sampler.join(200)
                }
                val decMs = (System.nanoTime() - decStart) / 1_000_000.0

                assertTrue("$name must decode on ART", decoded is BackupV4DecodeResult.Success)
                assertEquals(written, (decoded as BackupV4DecodeResult.Success).preview)
                val encDelta = (encPeak - encBase).coerceAtLeast(0.0)
                val decDelta = (decPeak - decBase).coerceAtLeast(0.0)
                val totalTitles = movieCount + seriesCount
                val totalWatched = seriesCount * watchedPerSeries
                Log.i(
                    "V4_ART_BENCH",
                    "CODEC_$name | titles=$totalTitles | watchedEp=$totalWatched | " +
                        "bytes=${file.length()} | " +
                        "encodeMs=${"%.1f".format(encMs)} | decodeMs=${"%.1f".format(decMs)} | " +
                        "encPeakMiB=${"%.1f".format(encPeak)} (delta ${"%.1f".format(encDelta)}) | " +
                        "decPeakMiB=${"%.1f".format(decPeak)} (delta ${"%.1f".format(decDelta)})"
                )
            } finally {
                file.delete()
            }
        }
    }

    private fun instantHeapMiB(): Double {
        val rt = Runtime.getRuntime()
        return (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
    }

    private fun usedHeapMiB(): Double {
        Runtime.getRuntime().gc()
        return instantHeapMiB()
    }
}
