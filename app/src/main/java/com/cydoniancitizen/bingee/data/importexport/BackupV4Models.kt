package com.cydoniancitizen.bingee.data.importexport

import java.time.Instant
import java.time.LocalDate

internal const val BACKUP_SCHEMA_VERSION_V4 = 4

/**
 * Symmetric operational bounds enforced identically on Backup JSON v4 export and import.
 *
 * Chosen to handle D5 (50,000 titles; 1,000,000 watched episodes) with 5x headroom while
 * protecting mobile devices from resource exhaustion, DoS nesting, and cross-platform overflow.
 */
internal object BackupV4Limits {
    /** IEEE-754 safe positive integer ceiling (2^53 - 1) for exact cross-platform IDs. */
    const val MAX_TMDB_ID = 9_007_199_254_740_991L

    /** Maximum total titles (`movies.size + series.size`), 5x D5 (50,000). */
    const val MAX_TITLES = 250_000

    /** Separate document-wide bound for additional IDs in the identity sets. */
    const val MAX_ALIASES = 250_000

    /** Maximum total watched episodes across all series, 5x D5 100%-watched (1,000,000). */
    const val MAX_WATCHED_EPISODES = 5_000_000

    /** Hard uncompressed UTF-8 byte ceiling (512 MiB), comfortably above 5x D5. */
    const val MAX_BACKUP_BYTES = 512L * 1024L * 1024L

    const val MAX_TITLE_LENGTH = 8_192
    const val MAX_KEY_LENGTH = 256
    const val MAX_TIMESTAMP_LENGTH = 64
    const val MAX_DATE_LENGTH = 16
    const val MAX_NUMBER_TOKEN_LENGTH = 32
    const val MAX_OBJECT_PROPERTIES = 256
    const val MAX_UNKNOWN_DEPTH = 16
    const val MAX_UNKNOWN_NODES = 1_024
    const val MIN_YEAR = 1
    const val MAX_YEAR = 9_999
    const val MIN_RATING = 1
    const val MAX_RATING = 10
}

internal data class BackupV4Rating(val value: Int, val ratedAt: Instant, val updatedAt: Instant = ratedAt)

internal data class BackupV4Movie(
    val tmdbId: Long,
    val title: String,
    val year: Int? = null,
    val addedAt: Instant? = null,
    val favorite: Boolean = false,
    val favoriteAddedAt: Instant? = null,
    val watchedAt: Instant? = null,
    val watchedDate: LocalDate? = null,
    val rating: BackupV4Rating? = null,
    val tmdbAliases: List<Long> = emptyList()
) {
    fun hasPersonalData(): Boolean = addedAt != null || favorite || watchedAt != null || rating != null
}

internal data class BackupV4WatchedEpisode(val tmdbId: Long, val season: Int, val episode: Int, val watchedAt: Instant)

internal data class BackupV4SeriesHeader(
    val tmdbId: Long,
    val title: String,
    val year: Int? = null,
    val addedAt: Instant? = null,
    val favorite: Boolean = false,
    val favoriteAddedAt: Instant? = null,
    val completedAt: Instant? = null,
    val watchedDate: LocalDate? = null,
    val abandoned: Boolean = false,
    val rating: BackupV4Rating? = null,
    val tmdbAliases: List<Long> = emptyList()
) {
    fun hasDirectPersonalData(): Boolean =
        addedAt != null || favorite || completedAt != null || abandoned || rating != null
}

internal data class BackupV4Series(
    val header: BackupV4SeriesHeader,
    val watchedEpisodes: List<BackupV4WatchedEpisode> = emptyList()
) {
    fun hasPersonalData(): Boolean = header.hasDirectPersonalData() || watchedEpisodes.isNotEmpty()
}

internal data class BackupV4Document(
    val formatId: String = BACKUP_FORMAT_ID,
    val schemaVersion: Int = BACKUP_SCHEMA_VERSION_V4,
    val exportedAt: Instant,
    val movies: List<BackupV4Movie>,
    val series: List<BackupV4Series>
)

internal data class BackupV4Preview(
    val schemaVersion: Int,
    val exportedAt: Instant,
    val movieCount: Int,
    val seriesCount: Int,
    val libraryCount: Int,
    val favoriteCount: Int,
    val watchedMovieCount: Int,
    val completedSeriesCount: Int,
    val abandonedSeriesCount: Int,
    val watchedEpisodeCount: Int,
    val ratingCount: Int,
    val currentLibraryCount: Int = 0
) {
    val mediaCount: Int
        get() = movieCount + seriesCount

    fun toBackupPreview(sourceSha256: String = "", sourceByteCount: Long = 0L): BackupPreview = BackupPreview(
        schemaVersion = schemaVersion,
        exportedAt = exportedAt.toString(),
        mediaCount = mediaCount,
        movieCount = movieCount,
        seriesCount = seriesCount,
        libraryCount = libraryCount,
        watchedMovieCount = watchedMovieCount,
        watchedEpisodeCount = watchedEpisodeCount,
        ratingCount = ratingCount,
        currentLibraryCount = currentLibraryCount,
        favoriteCount = favoriteCount,
        completedSeriesCount = completedSeriesCount,
        abandonedSeriesCount = abandonedSeriesCount,
        sourceSha256 = sourceSha256,
        sourceByteCount = sourceByteCount
    )
}

/**
 * Two-pass streaming callback sink for Backup JSON v4 decoding.
 *
 * Pass 1 validates the entire document and emits movies and series headers without buffering
 * watched episodes in memory. Pass 2 (run only when watched episodes exist and Pass 1 succeeds)
 * streams watched episodes directly from the source regardless of JSON property order.
 */
internal interface BackupV4RecordVisitor {
    fun onMovie(movie: BackupV4Movie) {}

    fun onSeriesHeader(seriesIndex: Int, series: BackupV4SeriesHeader) {}

    fun onWatchedEpisode(seriesIndex: Int, seriesTmdbId: Long, episode: BackupV4WatchedEpisode) {}

    fun onSeriesEpisodesEnd(seriesIndex: Int, seriesTmdbId: Long, watchedEpisodeCount: Int) {}
}

/**
 * Suspend two-pass streaming sink used by atomic Room v4 restore from a verified private file.
 * Keeps memory bounded regardless of per-series episode count or JSON property ordering.
 */
internal interface BackupV4RestoreSink {
    suspend fun onMovie(movie: BackupV4Movie)

    suspend fun onSeriesHeader(seriesIndex: Int, series: BackupV4SeriesHeader)

    suspend fun onHeadersComplete() {}

    suspend fun onWatchedEpisode(seriesIndex: Int, episode: BackupV4WatchedEpisode)

    suspend fun onSeriesEpisodesComplete(seriesIndex: Int) {}

    suspend fun onAllEpisodesComplete() {}
}

internal sealed interface BackupV4DecodeResult {
    data class Success(val preview: BackupV4Preview) : BackupV4DecodeResult

    data class Failure(val failure: BackupParseFailure) : BackupV4DecodeResult
}

internal fun parseCanonicalTmdbIdLongOrNull(raw: String): Long? {
    if (raw.isEmpty() || raw.length > BackupLimits.MAX_STRING) return null
    for (ch in raw) {
        if (ch !in '0'..'9') return null
    }
    val numeric = raw.toLongOrNull() ?: return null
    return numeric.takeIf { it in 1L..BackupV4Limits.MAX_TMDB_ID }
}

internal fun packEpisodeCoord(season: Int, episode: Int): Long =
    (season.toLong() shl 32) or (episode.toLong() and 0xFFFF_FFFFL)
