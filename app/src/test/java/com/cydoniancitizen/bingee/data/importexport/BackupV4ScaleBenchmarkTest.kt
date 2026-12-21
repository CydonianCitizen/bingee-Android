package com.cydoniancitizen.bingee.data.importexport

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/** Marker category separating long-running scale benchmarks from ordinary CI unit tests. */
interface BackupBenchmarkCategory

/**
 * Deterministic host-JVM scalability and size verification across datasets D1 through D5
 * (including the 100%-watched D5 variant), streaming directly through private temp files
 * with zero full-backup materialization.
 */
@Category(BackupBenchmarkCategory::class)
class BackupV4ScaleBenchmarkTest {
    private data class DatasetProfile(
        val name: String,
        val movies: Int,
        val series: Int,
        val knownEpisodesPerSeries: Int,
        val watchedEpisodesPerSeries: Int
    ) {
        val totalTitles: Int get() = movies + series
        val totalKnownEpisodes: Int get() = series * knownEpisodesPerSeries
        val totalWatchedEpisodes: Int get() = series * watchedEpisodesPerSeries
    }

    private val profiles = listOf(
        DatasetProfile("D1", movies = 60, series = 40, knownEpisodesPerSeries = 50, watchedEpisodesPerSeries = 30),
        DatasetProfile("D2", movies = 600, series = 400, knownEpisodesPerSeries = 50, watchedEpisodesPerSeries = 30),
        DatasetProfile(
            "D3",
            movies = 3_000,
            series = 2_000,
            knownEpisodesPerSeries = 50,
            watchedEpisodesPerSeries = 30
        ),
        DatasetProfile(
            "D4",
            movies = 12_000,
            series = 8_000,
            knownEpisodesPerSeries = 50,
            watchedEpisodesPerSeries = 30
        ),
        DatasetProfile(
            "D5",
            movies = 30_000,
            series = 20_000,
            knownEpisodesPerSeries = 50,
            watchedEpisodesPerSeries = 30
        ),
        DatasetProfile(
            "D5-100%",
            movies = 30_000,
            series = 20_000,
            knownEpisodesPerSeries = 50,
            watchedEpisodesPerSeries = 50
        )
    )

    @Test
    fun streamsAndValidatesD1ThroughD5AndFullWatchedVariant() {
        val exportedAt = Instant.parse("2026-08-04T10:00:00Z")
        val today = LocalDate.of(2026, 8, 18)
        val now = Instant.parse("2026-08-18T12:00:00Z")
        val baseAdded = Instant.parse("2025-01-01T00:00:00Z")
        val baseWatched = Instant.parse("2025-06-01T12:00:00Z")
        val manualDate = LocalDate.of(2025, 6, 1)

        // Warm up JIT with D1 once before recording measurements.
        runProfile(profiles.first(), exportedAt, today, now, baseAdded, baseWatched, manualDate, printResult = false)

        for (profile in profiles) {
            runProfile(profile, exportedAt, today, now, baseAdded, baseWatched, manualDate, printResult = true)
        }
    }

    private fun runProfile(
        profile: DatasetProfile,
        exportedAt: Instant,
        today: LocalDate,
        now: Instant,
        baseAdded: Instant,
        baseWatched: Instant,
        manualDate: LocalDate,
        printResult: Boolean
    ) {
        val tempFile = File.createTempFile("bingee-v4-${profile.name}-", ".json")
        try {
            val encodeBeforeHeap = gcUsedHeapBytes()
            var encodePeakHeap = encodeBeforeHeap
            val encodeStart = System.nanoTime()
            val writtenPreview = FileOutputStream(tempFile).use { fos ->
                BackupV4JsonWriter.open(fos, exportedAt).use { writer ->
                    writer.beginMovies()
                    for (i in 1..profile.movies) {
                        val inLibrary = i % 10 != 0
                        val isFavorite = i % 5 == 0
                        val hasFavoriteTs = isFavorite && i % 20 != 0
                        val isWatched = i % 2 == 0 || !inLibrary
                        val hasManualDate = isWatched && i % 4 == 0
                        val hasRating = i % 3 == 0
                        val ratedAt = baseAdded.plusSeconds(i.toLong())
                        val rating = if (hasRating) {
                            BackupV4Rating(
                                value = (i % 10) + 1,
                                ratedAt = ratedAt,
                                updatedAt = if (i % 6 == 0) ratedAt.plusSeconds(3600) else ratedAt
                            )
                        } else {
                            null
                        }
                        writer.writeMovie(
                            BackupV4Movie(
                                tmdbId = i.toLong(),
                                title = "Movie Title $i",
                                year = 1970 + (i % 56),
                                addedAt = if (inLibrary) baseAdded.plusSeconds(i.toLong()) else null,
                                favorite = isFavorite,
                                favoriteAddedAt = if (hasFavoriteTs) baseAdded.plusSeconds(i.toLong() + 60) else null,
                                watchedAt = if (isWatched) baseWatched.plusSeconds(i.toLong()) else null,
                                watchedDate = if (hasManualDate) manualDate else null,
                                rating = rating
                            )
                        )
                    }
                    writer.endMovies()

                    writer.beginSeriesList()
                    var episodeId = 1L
                    for (s in 1..profile.series) {
                        val inLibrary = s % 10 != 0
                        val isFavorite = s % 5 == 0
                        val isCompleted = s % 4 == 0
                        val isAbandoned = inLibrary && s % 15 == 0
                        val hasRating = s % 3 == 0
                        val ratedAt = baseAdded.plusSeconds(s.toLong())
                        val rating = if (hasRating) {
                            BackupV4Rating(
                                value = (s % 10) + 1,
                                ratedAt = ratedAt,
                                updatedAt = if (s % 6 == 0) ratedAt.plusSeconds(7200) else ratedAt
                            )
                        } else {
                            null
                        }
                        writer.beginSeries(
                            BackupV4SeriesHeader(
                                tmdbId = s.toLong(), // Intentionally overlaps movie IDs to verify cross-type safety.
                                title = "Series Title $s",
                                year = 1980 + (s % 46),
                                addedAt = if (inLibrary) baseAdded.plusSeconds(s.toLong()) else null,
                                favorite = isFavorite,
                                favoriteAddedAt = if (isFavorite) baseAdded.plusSeconds(s.toLong() + 60) else null,
                                completedAt = if (isCompleted) baseWatched.plusSeconds(s.toLong()) else null,
                                watchedDate = if (isCompleted && s % 8 == 0) manualDate else null,
                                abandoned = isAbandoned,
                                rating = rating
                            )
                        )
                        for (epIndex in 0 until profile.watchedEpisodesPerSeries) {
                            // Include season 0 specials for the first episode of every 10th series.
                            val season = if (epIndex == 0 && s % 10 == 0) 0 else (epIndex / 10) + 1
                            val episode = if (season == 0) 1 else (epIndex % 10) + 1
                            writer.writeWatchedEpisode(
                                BackupV4WatchedEpisode(
                                    tmdbId = episodeId++,
                                    season = season,
                                    episode = episode,
                                    watchedAt = baseWatched.plusSeconds(epIndex.toLong() * 1800L)
                                )
                            )
                        }
                        writer.endSeries()
                        if (s % 2_000 == 0) encodePeakHeap = maxOf(encodePeakHeap, instantUsedHeapBytes())
                    }
                    writer.endSeriesList()
                    val done = writer.finish()
                    encodePeakHeap = maxOf(encodePeakHeap, instantUsedHeapBytes())
                    done
                }
            }
            val encodeMs = (System.nanoTime() - encodeStart) / 1_000_000.0
            val fileBytes = tempFile.length()

            assertEquals(profile.movies, writtenPreview.movieCount)
            assertEquals(profile.series, writtenPreview.seriesCount)
            assertEquals(profile.totalWatchedEpisodes, writtenPreview.watchedEpisodeCount)
            assertTrue("Encoded size must stay within v4 limit", fileBytes <= BackupV4Limits.MAX_BACKUP_BYTES)

            val decodeBeforeHeap = gcUsedHeapBytes()
            var decodePeakHeap = decodeBeforeHeap
            val sampler = Thread {
                while (!Thread.currentThread().isInterrupted) {
                    val sample = instantUsedHeapBytes()
                    if (sample > decodePeakHeap) decodePeakHeap = sample
                    try {
                        Thread.sleep(5)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }.apply { isDaemon = true }
            sampler.start()
            val decodeStart = System.nanoTime()
            val decoded = try {
                FileInputStream(tempFile).use { fis ->
                    BackupV4JsonDecoder.decode(
                        input = fis,
                        today = today,
                        now = now,
                        currentLibraryCount = 0
                    )
                }
            } finally {
                val endSample = instantUsedHeapBytes()
                if (endSample > decodePeakHeap) decodePeakHeap = endSample
                sampler.interrupt()
                sampler.join(200)
            }
            val decodeMs = (System.nanoTime() - decodeStart) / 1_000_000.0
            val decodeAfterGcHeap = gcUsedHeapBytes()

            assertTrue("${profile.name} must validate cleanly", decoded is BackupV4DecodeResult.Success)
            val preview = (decoded as BackupV4DecodeResult.Success).preview
            assertEquals(writtenPreview, preview)

            if (printResult) {
                val sizeMiB = fileBytes / (1024.0 * 1024.0)
                println(
                    "V4_HOST_BENCH | ${profile.name} | titles=${profile.totalTitles} | " +
                        "knownEp=${profile.totalKnownEpisodes} | watchedEp=${profile.totalWatchedEpisodes} | " +
                        "bytes=$fileBytes (${"%.2f".format(sizeMiB)} MiB) | " +
                        "encodeMs=${"%.1f".format(encodeMs)} | decodeMs=${"%.1f".format(decodeMs)} | " +
                        "encPeakDeltaMiB=${"%.1f".format(
                            (encodePeakHeap - encodeBeforeHeap).coerceAtLeast(0L) / 1048576.0
                        )} | " +
                        "decPeakDeltaMiB=${"%.1f".format(
                            (decodePeakHeap - decodeBeforeHeap).coerceAtLeast(0L) / 1048576.0
                        )} | " +
                        "postGcHeapMiB=${"%.1f".format(decodeAfterGcHeap / 1048576.0)}"
                )
            }
        } finally {
            tempFile.delete()
        }
    }

    private fun instantUsedHeapBytes(): Long {
        val rt = Runtime.getRuntime()
        return rt.totalMemory() - rt.freeMemory()
    }

    private fun gcUsedHeapBytes(): Long {
        System.gc()
        return instantUsedHeapBytes()
    }
}
