package com.cydoniancitizen.bingee.data.importexport

import android.content.Context
import android.os.Debug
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
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Marker annotation separating long-running Android benchmarks from ordinary CI tests. */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class BackupBenchmark

/**
 * Real on-disk Android Room WAL end-to-end benchmark for Phase 3:
 *   Room -> export v4 -> acquire/validate -> atomic restore Room -> independent personal-data oracle -> re-export.
 *
 * Uses the exact deterministic dataset profiles (D1..D5 and D5-100%) from BackupV4ScaleBenchmarkTest.
 * Reports actual file size, export/validation/restore/restore call times, ART heap, process PSS &
 * native heap, temporary disk usage, peak WAL growth, and independent equivalence verification.
 */
@BackupBenchmark
@RunWith(AndroidJUnit4::class)
class BackupV4EndToEndBenchmarkTest {
    private data class Profile(val name: String, val movies: Int, val series: Int, val watchedEpisodesPerSeries: Int) {
        val totalTitles: Int get() = movies + series
        val totalWatchedEpisodes: Int get() = series * watchedEpisodesPerSeries
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val exportedAt = Instant.parse("2026-08-04T10:00:00Z")
    private val today = LocalDate.of(2026, 8, 18)
    private val now = Instant.parse("2026-08-18T12:00:00Z")
    private val baseAdded = Instant.parse("2025-01-01T00:00:00Z")
    private val baseWatched = Instant.parse("2025-06-01T12:00:00Z")
    private val manualDate = LocalDate.of(2025, 6, 1)

    @Test
    fun benchmarkEndToEndD1() = runBlocking {
        runEndToEndProfile(Profile("D1", movies = 60, series = 40, watchedEpisodesPerSeries = 30), log = true)
    }

    @Test
    fun benchmarkEndToEndD2() = runBlocking {
        runEndToEndProfile(Profile("D2", movies = 600, series = 400, watchedEpisodesPerSeries = 30), log = true)
    }

    @Test
    fun benchmarkEndToEndD3() = runBlocking {
        runEndToEndProfile(Profile("D3", movies = 3_000, series = 2_000, watchedEpisodesPerSeries = 30), log = true)
    }

    @Test
    fun benchmarkEndToEndD4() = runBlocking {
        runEndToEndProfile(Profile("D4", movies = 12_000, series = 8_000, watchedEpisodesPerSeries = 30), log = true)
    }

    @Test
    fun benchmarkEndToEndD5() = runBlocking {
        runEndToEndProfile(Profile("D5", movies = 30_000, series = 20_000, watchedEpisodesPerSeries = 30), log = true)
    }

    @Test
    fun benchmarkEndToEndD5FullWatched() = runBlocking {
        runEndToEndProfile(
            Profile("D5-100%", movies = 30_000, series = 20_000, watchedEpisodesPerSeries = 50),
            log = true
        )
    }

    private suspend fun runEndToEndProfile(profile: Profile, log: Boolean) {
        val dbName = "bingee-e2e-bench-${profile.name}.db"
        context.deleteDatabase(dbName)
        val dbFile = context.getDatabasePath(dbName)
        val walFile = File(dbFile.absolutePath + "-wal")
        val exportFile = File(context.cacheDir, "e2e-export-${profile.name}.json")
        val reexportFile = File(context.cacheDir, "e2e-reexport-${profile.name}.json")
        val stagingStore = BackupStagingFileStore(context)
        var staged: StagedBackupFile? = null

        val db = Room.databaseBuilder(context, BingeeDatabase::class.java, dbName).build()
        try {
            val store = BackupDataStore(
                db,
                db.portableSnapshotDao(),
                db.releaseEventDao(),
                DataStoreReleaseNotificationPreferences(context, db, db.portableSnapshotDao()),
                PortableUserPreferencesStore(context, db, db.portableSnapshotDao()),
                RestoreGeneration()
            )

            // 1. Seed initial Room database directly in batches (matching deterministic profile).
            seedDeterministicDatabase(db, profile)
            val beforeFingerprint = db.portableSnapshotDao().readPersonalStateFingerprint()
            val beforeCounts = readRowCounts(db)

            // 2. Export v4 from Room -> file.
            val expBaseHeap = gcHeapMiB()
            val exportStart = System.nanoTime()
            val exportedPreview = store.exportV4ToFile(exportedAt, exportFile)
            val exportMs = (System.nanoTime() - exportStart) / 1_000_000.0
            val expHeap = instantHeapMiB()
            val fileBytes = exportFile.length()

            // 3. Acquire streaming to private staging file + Validate via BackupArchiveInspector.
            val valBaseHeap = gcHeapMiB()
            var valPeakHeap = valBaseHeap
            val valSampler = startHeapSampler { s -> if (s > valPeakHeap) valPeakHeap = s }
            val acquireStart = System.nanoTime()
            val acquired = stagingStore.acquireFromStream({ exportFile.inputStream() }) as BackupAcquireResult.Success
            staged = acquired.staged
            val acquireMs = (System.nanoTime() - acquireStart) / 1_000_000.0
            val validateStart = System.nanoTime()
            val inspected = try {
                BackupArchiveInspector.inspect(staged.file, today, now, beforeCounts.libraryCount)
            } finally {
                valPeakHeap = maxOf(valPeakHeap, instantHeapMiB())
                valSampler.interrupt()
                valSampler.join(200)
            }
            val validateMs = (System.nanoTime() - validateStart) / 1_000_000.0
            assertTrue("${profile.name} validation must succeed", inspected is BackupInspectResult.V4)
            val preview = (inspected as BackupInspectResult.V4).preview
            assertEquals(exportedPreview.movieCount, preview.movieCount)
            assertEquals(exportedPreview.seriesCount, preview.seriesCount)
            assertEquals(exportedPreview.watchedEpisodeCount, preview.watchedEpisodeCount)

            // 4. Checkpoint seeded WAL so WAL growth reflects strictly the atomic restore transaction.
            db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
            val walBefore = if (walFile.exists()) walFile.length() else 0L
            val peakWalBytes = AtomicLong(walBefore)
            val resBaseHeap = gcHeapMiB()
            var resPeakHeap = resBaseHeap
            val resSampler = startSampler(walFile, peakWalBytes) { s -> if (s > resPeakHeap) resPeakHeap = s }

            val restoreStart = System.nanoTime()
            var restoreCallMs = 0.0
            try {
                // Measure total restore (pre-verify + single Room transaction).
                val txStart = System.nanoTime()
                store.restoreV4(staged, preview)
                restoreCallMs = (System.nanoTime() - txStart) / 1_000_000.0
            } finally {
                resPeakHeap = maxOf(resPeakHeap, instantHeapMiB())
                if (walFile.exists()) {
                    peakWalBytes.accumulateAndGet(walFile.length(), ::maxOf)
                }
                resSampler.interrupt()
                resSampler.join(200)
            }
            val restoreMs = (System.nanoTime() - restoreStart) / 1_000_000.0
            val walAfter = if (walFile.exists()) walFile.length() else 0L
            val memInfo = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
            val totalPssMiB = memInfo.totalPss / 1024.0
            val nativeHeapMiB = Debug.getNativeHeapAllocatedSize() / (1024.0 * 1024.0)

            // 5. Independent Room personal-data equivalence check (row counts + aggregates + re-export parity).
            val afterCounts = readRowCounts(db)
            assertEquals("${profile.name} personal table row counts must match", beforeCounts, afterCounts)
            val afterFingerprint = db.portableSnapshotDao().readPersonalStateFingerprint()
            assertEquals(beforeFingerprint.libraryCount, afterFingerprint.libraryCount)
            assertEquals(beforeFingerprint.favoriteCount, afterFingerprint.favoriteCount)
            assertEquals(beforeFingerprint.ratingCount, afterFingerprint.ratingCount)
            assertEquals(beforeFingerprint.ratingValueSum, afterFingerprint.ratingValueSum)
            assertEquals(beforeFingerprint.movieProgressCount, afterFingerprint.movieProgressCount)
            assertEquals(beforeFingerprint.seriesProgressCount, afterFingerprint.seriesProgressCount)
            assertEquals(beforeFingerprint.abandonedCount, afterFingerprint.abandonedCount)
            assertEquals(beforeFingerprint.episodeProgressCount, afterFingerprint.episodeProgressCount)
            assertEquals(beforeFingerprint.libraryMaxAddedAt, afterFingerprint.libraryMaxAddedAt)
            assertEquals(beforeFingerprint.episodeMaxWatchedAt, afterFingerprint.episodeMaxWatchedAt)

            // 6. Immediate offline re-export and SHA-256 byte-for-byte parity!
            val reexportStart = System.nanoTime()
            val reexportedPreview = store.exportV4ToFile(exportedAt, reexportFile)
            val reexportMs = (System.nanoTime() - reexportStart) / 1_000_000.0
            assertEquals(exportedPreview, reexportedPreview)
            assertEquals(fileBytes, reexportFile.length())
            val reexportAcquired = stagingStore.acquireFromStream({
                reexportFile.inputStream()
            }) as BackupAcquireResult.Success
            val reexportShaMatches = reexportAcquired.staged.sha256Hex == staged.sha256Hex
            reexportAcquired.staged.delete()
            assertTrue("${profile.name} offline re-export must be byte-identical to initial export", reexportShaMatches)

            if (log) {
                val sizeMiB = fileBytes / (1024.0 * 1024.0)
                val walPeakMiB = peakWalBytes.get() / (1024.0 * 1024.0)
                val walGrowthMiB = (peakWalBytes.get() - walBefore).coerceAtLeast(0L) / (1024.0 * 1024.0)
                val tempDiskMiB = staged.byteCount / (1024.0 * 1024.0)
                Log.i(
                    "V4_E2E_BENCH",
                    "${profile.name} | titles=${profile.totalTitles} | watchedEp=${profile.totalWatchedEpisodes} | " +
                        "fileBytes=$fileBytes (${"%.2f".format(sizeMiB)} MiB) | " +
                        "exportMs=${"%.1f".format(exportMs)} | acquireMs=${"%.1f".format(acquireMs)} | " +
                        "validateMs=${"%.1f".format(validateMs)} | restoreMs=${"%.1f".format(restoreMs)} | " +
                        "restoreCallMs=${"%.1f".format(restoreCallMs)} | reexportMs=${"%.1f".format(reexportMs)} | " +
                        "expHeapMiB=${"%.1f".format(expHeap)} (base ${"%.1f".format(expBaseHeap)}) | " +
                        "valPeakHeapMiB=${"%.1f".format(valPeakHeap)} (base ${"%.1f".format(valBaseHeap)}) | " +
                        "resPeakHeapMiB=${"%.1f".format(resPeakHeap)} (base ${"%.1f".format(resBaseHeap)}) | " +
                        "pssMiB=${"%.1f".format(totalPssMiB)} | nativeMiB=${"%.1f".format(nativeHeapMiB)} | " +
                        "tempDiskMiB=${"%.2f".format(tempDiskMiB)} | " +
                        "walPeakMiB=${"%.2f".format(
                            walPeakMiB
                        )} (growth ${"%.2f".format(
                            walGrowthMiB
                        )} MiB, after ${"%.2f".format(walAfter / 1048576.0)} MiB) | " +
                        "oracleEquiv=PASS | reexportSha256Match=$reexportShaMatches"
                )
            }
        } finally {
            staged?.delete()
            exportFile.delete()
            reexportFile.delete()
            db.close()
            context.deleteDatabase(dbName)
        }
    }

    private data class PersonalRowCounts(
        val mediaCount: Int,
        val refCount: Int,
        val libraryCount: Int,
        val favoriteCount: Int,
        val movieProgressCount: Int,
        val seriesProgressCount: Int,
        val abandonedCount: Int,
        val ratingCount: Int,
        val seasonCount: Int,
        val episodeCount: Int,
        val episodeProgressCount: Int
    )

    private suspend fun readRowCounts(db: BingeeDatabase): PersonalRowCounts {
        val sqlDb = db.openHelper.readableDatabase
        fun count(query: String): Int = sqlDb.query(query).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
        return PersonalRowCounts(
            mediaCount = count("SELECT COUNT(*) FROM media_entries"),
            refCount = count("SELECT COUNT(*) FROM external_refs"),
            libraryCount = count("SELECT COUNT(*) FROM library_entries"),
            favoriteCount = count("SELECT COUNT(*) FROM media_entries WHERE is_favorite = 1"),
            movieProgressCount = count("SELECT COUNT(*) FROM movie_watch_progress"),
            seriesProgressCount = count("SELECT COUNT(*) FROM series_watch_progress"),
            abandonedCount = count("SELECT COUNT(*) FROM series_state_overrides WHERE is_abandoned = 1"),
            ratingCount = count("SELECT COUNT(*) FROM media_ratings"),
            seasonCount = count("SELECT COUNT(*) FROM seasons"),
            episodeCount = count("SELECT COUNT(*) FROM episodes"),
            episodeProgressCount = count("SELECT COUNT(*) FROM episode_watch_progress")
        )
    }

    private suspend fun seedDeterministicDatabase(db: BingeeDatabase, profile: Profile) {
        val dao = db.portableSnapshotDao()
        val batchSize = 500
        db.withTransaction {
            // Seed movies in batches of 500.
            var i = 1
            while (i <= profile.movies) {
                val end = minOf(i + batchSize - 1, profile.movies)
                val entities = ArrayList<MediaEntity>(end - i + 1)
                for (m in i..end) {
                    val isFav = m % 5 == 0
                    val hasFavTs = isFav && m % 20 != 0
                    entities.add(
                        MediaEntity(
                            mediaType = MediaType.MOVIE,
                            title = "Movie Title $m",
                            originalTitle = null,
                            overview = null,
                            posterUrl = null,
                            releaseDate = null,
                            releaseYear = 1970 + (m % 56),
                            createdAt = exportedAt,
                            metadataUpdatedAt = exportedAt,
                            isFavorite = isFav,
                            favoriteAddedAt = if (hasFavTs) baseAdded.plusSeconds(m.toLong() + 60) else null
                        )
                    )
                }
                val ids = dao.insertMediaBatch(entities)
                val refs = ArrayList<ExternalRefEntity>(ids.size)
                val memberships = ArrayList<LibraryMembershipEntity>()
                val progress = ArrayList<MovieWatchProgressEntity>()
                val ratings = ArrayList<MediaRatingEntity>()
                for (idx in ids.indices) {
                    val m = i + idx
                    val localId = ids[idx]
                    val inLibrary = m % 10 != 0
                    val isWatched = m % 2 == 0 || !inLibrary
                    val hasManualDate = isWatched && m % 4 == 0
                    val hasRating = m % 3 == 0
                    refs.add(ExternalRefEntity(localId, MediaSource.TMDB, MediaType.MOVIE, m.toString()))
                    if (inLibrary) memberships.add(LibraryMembershipEntity(localId, baseAdded.plusSeconds(m.toLong())))
                    if (isWatched) {
                        progress.add(
                            MovieWatchProgressEntity(
                                localId,
                                baseWatched.plusSeconds(m.toLong()),
                                if (hasManualDate) manualDate else null
                            )
                        )
                    }
                    if (hasRating) {
                        val ratedAt = baseAdded.plusSeconds(m.toLong())
                        ratings.add(
                            MediaRatingEntity(
                                localId,
                                (m % 10) + 1,
                                ratedAt,
                                if (m % 6 == 0) ratedAt.plusSeconds(3600) else ratedAt
                            )
                        )
                    }
                }
                dao.insertExternalRefs(refs)
                if (memberships.isNotEmpty()) dao.insertMemberships(memberships)
                if (progress.isNotEmpty()) dao.insertMovieProgressBatch(progress)
                if (ratings.isNotEmpty()) dao.insertRatings(ratings)
                i = end + 1
            }

            // Seed series + watched episodes in batches.
            var epGlobalId = 1L
            var s = 1
            while (s <= profile.series) {
                val end = minOf(s + batchSize - 1, profile.series)
                val entities = ArrayList<MediaEntity>(end - s + 1)
                for (cur in s..end) {
                    val isFav = cur % 5 == 0
                    entities.add(
                        MediaEntity(
                            mediaType = MediaType.SERIES,
                            title = "Series Title $cur",
                            originalTitle = null,
                            overview = null,
                            posterUrl = null,
                            releaseDate = null,
                            releaseYear = 1980 + (cur % 46),
                            createdAt = exportedAt,
                            metadataUpdatedAt = exportedAt,
                            isFavorite = isFav,
                            favoriteAddedAt = if (isFav) baseAdded.plusSeconds(cur.toLong() + 60) else null
                        )
                    )
                }
                val ids = dao.insertMediaBatch(entities)
                val refs = ArrayList<ExternalRefEntity>(ids.size)
                val memberships = ArrayList<LibraryMembershipEntity>()
                val seriesProgress = ArrayList<SeriesWatchProgressEntity>()
                val overrides = ArrayList<SeriesStateOverrideEntity>()
                val ratings = ArrayList<MediaRatingEntity>()
                for (idx in ids.indices) {
                    val cur = s + idx
                    val localId = ids[idx]
                    val inLibrary = cur % 10 != 0
                    val isCompleted = cur % 4 == 0
                    val isAbandoned = inLibrary && cur % 15 == 0
                    val hasRating = cur % 3 == 0
                    refs.add(ExternalRefEntity(localId, MediaSource.TMDB, MediaType.SERIES, cur.toString()))
                    if (inLibrary) {
                        memberships.add(
                            LibraryMembershipEntity(localId, baseAdded.plusSeconds(cur.toLong()))
                        )
                    }
                    if (isCompleted) {
                        seriesProgress.add(
                            SeriesWatchProgressEntity(
                                localId,
                                if (cur % 8 == 0) manualDate else null,
                                baseWatched.plusSeconds(cur.toLong())
                            )
                        )
                    }
                    if (isAbandoned) overrides.add(SeriesStateOverrideEntity(localId, isAbandoned = true))
                    if (hasRating) {
                        val ratedAt = baseAdded.plusSeconds(cur.toLong())
                        ratings.add(
                            MediaRatingEntity(
                                localId,
                                (cur % 10) + 1,
                                ratedAt,
                                if (cur % 6 == 0) ratedAt.plusSeconds(7200) else ratedAt
                            )
                        )
                    }
                }
                dao.insertExternalRefs(refs)
                if (memberships.isNotEmpty()) dao.insertMemberships(memberships)
                if (seriesProgress.isNotEmpty()) dao.insertSeriesProgressBatch(seriesProgress)
                if (overrides.isNotEmpty()) dao.insertSeriesStateOverrides(overrides)
                if (ratings.isNotEmpty()) dao.insertRatings(ratings)

                // Insert stub seasons + watched episodes for this series batch.
                val epBuffer = ArrayList<EpisodeEntity>(batchSize)
                val epProgInstants = ArrayList<Instant>(batchSize)
                suspend fun flushEpBuffer() {
                    if (epBuffer.isEmpty()) return
                    val epIds = dao.insertEpisodes(epBuffer)
                    val progs = ArrayList<EpisodeWatchProgressEntity>(epIds.size)
                    for (k in epIds.indices) {
                        progs.add(EpisodeWatchProgressEntity(epIds[k], epProgInstants[k]))
                    }
                    dao.insertEpisodeProgressBatch(progs)
                    epBuffer.clear()
                    epProgInstants.clear()
                }

                for (idx in ids.indices) {
                    val cur = s + idx
                    val localId = ids[idx]
                    val seasonNums = linkedSetOf<Int>()
                    for (epIndex in 0 until profile.watchedEpisodesPerSeries) {
                        val season = if (epIndex == 0 && cur % 10 == 0) 0 else (epIndex / 10) + 1
                        seasonNums.add(season)
                    }
                    val orderedSeasons = seasonNums.toList()
                    val seasonIds = dao.insertSeasons(
                        orderedSeasons.map { seasonNum ->
                            SeasonEntity(
                                localMediaId = localId,
                                source = MediaSource.TMDB,
                                externalId = null,
                                seasonNumber = seasonNum,
                                name = null,
                                overview = null,
                                posterUrl = null,
                                airDate = null,
                                episodeCount = 0,
                                metadataUpdatedAt = exportedAt,
                                episodesFetchedAt = null
                            )
                        }
                    )
                    val seasonIdMap = HashMap<Int, Long>(orderedSeasons.size * 2)
                    for (k in orderedSeasons.indices) seasonIdMap[orderedSeasons[k]] = seasonIds[k]

                    for (epIndex in 0 until profile.watchedEpisodesPerSeries) {
                        val season = if (epIndex == 0 && cur % 10 == 0) 0 else (epIndex / 10) + 1
                        val episode = if (season == 0) 1 else (epIndex % 10) + 1
                        epBuffer.add(
                            EpisodeEntity(
                                localSeasonId = seasonIdMap.getValue(season),
                                source = MediaSource.TMDB,
                                externalId = (epGlobalId++).toString(),
                                episodeNumber = episode,
                                title = null,
                                overview = null,
                                airDate = null,
                                runtimeMinutes = null,
                                stillUrl = null,
                                metadataUpdatedAt = exportedAt
                            )
                        )
                        epProgInstants.add(baseWatched.plusSeconds(epIndex.toLong() * 1800L))
                        if (epBuffer.size >= batchSize) flushEpBuffer()
                    }
                }
                flushEpBuffer()
                s = end + 1
            }
        }
    }

    private fun startHeapSampler(onSample: (Double) -> Unit): Thread = Thread {
        while (!Thread.currentThread().isInterrupted) {
            onSample(instantHeapMiB())
            try {
                Thread.sleep(5)
            } catch (_: InterruptedException) {
                break
            }
        }
    }.apply {
        isDaemon = true
        start()
    }

    private fun startSampler(walFile: File, peakWal: AtomicLong, onHeap: (Double) -> Unit): Thread = Thread {
        while (!Thread.currentThread().isInterrupted) {
            onHeap(instantHeapMiB())
            if (walFile.exists()) {
                peakWal.accumulateAndGet(walFile.length(), ::maxOf)
            }
            try {
                Thread.sleep(5)
            } catch (_: InterruptedException) {
                break
            }
        }
    }.apply {
        isDaemon = true
        start()
    }

    private fun instantHeapMiB(): Double {
        val rt = Runtime.getRuntime()
        return (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
    }

    private fun gcHeapMiB(): Double {
        Runtime.getRuntime().gc()
        return instantHeapMiB()
    }
}
