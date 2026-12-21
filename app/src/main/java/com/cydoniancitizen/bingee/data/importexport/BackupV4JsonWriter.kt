package com.cydoniancitizen.bingee.data.importexport

import com.google.gson.stream.JsonWriter
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.Closeable
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.time.Instant

/**
 * Streaming compact UTF-8 JSON encoder for Backup v4.
 *
 * Enforces the same limits, identity uniqueness, and cross-field invariants as
 * [BackupV4JsonDecoder], omits absent optional fields and default values, and never
 * materializes the whole backup in memory.
 */
internal object BackupV4JsonWriter {
    private const val STREAM_BUFFER_BYTES = 64 * 1024

    fun open(output: OutputStream, exportedAt: Instant, maxBytes: Long = BackupV4Limits.MAX_BACKUP_BYTES): Session =
        Session(output, exportedAt, maxBytes)

    fun writeDocument(
        output: OutputStream,
        document: BackupV4Document,
        maxBytes: Long = BackupV4Limits.MAX_BACKUP_BYTES
    ): BackupV4Preview {
        if (document.formatId != BACKUP_FORMAT_ID) throw BackupExportFailure(BackupFailureKind.WRONG_FORMAT)
        if (document.schemaVersion != BACKUP_SCHEMA_VERSION_V4) {
            throw BackupExportFailure(BackupFailureKind.UNSUPPORTED_VERSION)
        }
        return open(output, document.exportedAt, maxBytes).use { session ->
            session.beginMovies()
            document.movies.forEach(session::writeMovie)
            session.endMovies()
            session.beginSeriesList()
            document.series.forEach { series ->
                session.beginSeries(series.header)
                series.watchedEpisodes.forEach(session::writeWatchedEpisode)
                session.endSeries()
            }
            session.endSeriesList()
            session.finish()
        }
    }

    internal class Session(target: OutputStream, private val exportedAt: Instant, maxBytes: Long) : Closeable {
        private enum class State {
            ROOT_OPEN,
            MOVIES_OPEN,
            AFTER_MOVIES,
            SERIES_LIST_OPEN,
            SERIES_OBJECT_OPEN,
            SERIES_EPISODES_OPEN,
            AFTER_SERIES_LIST,
            FINISHED,
            FAILED
        }

        private val limitedStream = ByteLimitOutputStream(NonClosingOutputStream(target), maxBytes)
        private val bufferedStream = BufferedOutputStream(limitedStream, STREAM_BUFFER_BYTES)
        private val writer = JsonWriter(
            BufferedWriter(OutputStreamWriter(bufferedStream, StandardCharsets.UTF_8), STREAM_BUFFER_BYTES)
        )

        private var state = State.ROOT_OPEN
        private var aliasCount = 0
        private val seenMovieIds = PositiveLongHashSet()
        private val seenSeriesIds = PositiveLongHashSet()
        private val seenEpisodeIds = PositiveLongHashSet()
        private val currentSeriesEpisodeIdToCoord = PositiveLongLongMap()
        private val currentSeriesCoords = PositiveLongHashSet()

        private var activeSeriesHeader: BackupV4SeriesHeader? = null
        private var activeSeriesEpisodeCount = 0

        private var movieCount = 0
        private var seriesCount = 0
        private var libraryCount = 0
        private var favoriteCount = 0
        private var watchedMovieCount = 0
        private var completedSeriesCount = 0
        private var abandonedSeriesCount = 0
        private var watchedEpisodeCount = 0
        private var ratingCount = 0

        val bytesWritten: Long
            get() = limitedStream.writtenBytes

        init {
            val exportedAtText = BackupV4TimeCodec.formatUtcInstant(exportedAt)
            writer.serializeNulls = false
            writer.beginObject()
            writer.name("formatId").value(BACKUP_FORMAT_ID)
            writer.name("schemaVersion").value(BACKUP_SCHEMA_VERSION_V4)
            writer.name("exportedAt").value(exportedAtText)
        }

        fun beginMovies() = guarded {
            check(state == State.ROOT_OPEN) { "Invalid writer state: $state" }
            writer.name("movies").beginArray()
            state = State.MOVIES_OPEN
        }

        fun writeMovie(movie: BackupV4Movie) = guarded {
            check(state == State.MOVIES_OPEN) { "Invalid writer state: $state" }
            validateMovie(movie)
            if (movieCount + seriesCount >= BackupV4Limits.MAX_TITLES) {
                throw BackupExportFailure(BackupFailureKind.EXPORT_TOO_LARGE)
            }
            if (!seenMovieIds.add(movie.tmdbId)) {
                throw BackupExportFailure(BackupFailureKind.DUPLICATE_IDENTITY)
            }

            writer.beginObject()
            writer.name("tmdbId").value(movie.tmdbId)
            writeAliases(movie.tmdbAliases, seenMovieIds)
            writer.name("title").value(movie.title)
            movie.year?.let { writer.name("year").value(it) }
            movie.addedAt?.let {
                writer.name("addedAt").value(BackupV4TimeCodec.formatUtcInstant(it))
                libraryCount++
            }
            if (movie.favorite) {
                writer.name("favorite").value(true)
                favoriteCount++
                movie.favoriteAddedAt?.let {
                    writer.name("favoriteAddedAt").value(BackupV4TimeCodec.formatUtcInstant(it))
                }
            }
            movie.watchedAt?.let {
                writer.name("watchedAt").value(BackupV4TimeCodec.formatUtcInstant(it))
                watchedMovieCount++
                movie.watchedDate?.let { date ->
                    writer.name("watchedDate").value(BackupV4TimeCodec.formatLocalDate(date))
                }
            }
            movie.rating?.let {
                writeRating(it)
                ratingCount++
            }
            writer.endObject()
            movieCount++
        }

        fun endMovies() = guarded {
            check(state == State.MOVIES_OPEN) { "Invalid writer state: $state" }
            writer.endArray()
            state = State.AFTER_MOVIES
        }

        fun beginSeriesList() = guarded {
            check(state == State.AFTER_MOVIES) { "Invalid writer state: $state" }
            writer.name("series").beginArray()
            state = State.SERIES_LIST_OPEN
        }

        fun beginSeries(header: BackupV4SeriesHeader) = guarded {
            check(state == State.SERIES_LIST_OPEN) { "Invalid writer state: $state" }
            validateSeriesHeader(header)
            if (movieCount + seriesCount >= BackupV4Limits.MAX_TITLES) {
                throw BackupExportFailure(BackupFailureKind.EXPORT_TOO_LARGE)
            }
            if (!seenSeriesIds.add(header.tmdbId)) {
                throw BackupExportFailure(BackupFailureKind.DUPLICATE_IDENTITY)
            }

            currentSeriesEpisodeIdToCoord.clear()
            currentSeriesCoords.clear()
            activeSeriesHeader = header
            activeSeriesEpisodeCount = 0

            writer.beginObject()
            writer.name("tmdbId").value(header.tmdbId)
            writeAliases(header.tmdbAliases, seenSeriesIds)
            writer.name("title").value(header.title)
            header.year?.let { writer.name("year").value(it) }
            header.addedAt?.let {
                writer.name("addedAt").value(BackupV4TimeCodec.formatUtcInstant(it))
                libraryCount++
            }
            if (header.favorite) {
                writer.name("favorite").value(true)
                favoriteCount++
                header.favoriteAddedAt?.let {
                    writer.name("favoriteAddedAt").value(BackupV4TimeCodec.formatUtcInstant(it))
                }
            }
            header.completedAt?.let {
                writer.name("completedAt").value(BackupV4TimeCodec.formatUtcInstant(it))
                completedSeriesCount++
                header.watchedDate?.let { date ->
                    writer.name("watchedDate").value(BackupV4TimeCodec.formatLocalDate(date))
                }
            }
            if (header.abandoned) {
                writer.name("abandoned").value(true)
                abandonedSeriesCount++
            }
            header.rating?.let {
                writeRating(it)
                ratingCount++
            }
            state = State.SERIES_OBJECT_OPEN
        }

        fun writeWatchedEpisode(episode: BackupV4WatchedEpisode) = guarded {
            check(state == State.SERIES_OBJECT_OPEN || state == State.SERIES_EPISODES_OPEN) {
                "Invalid writer state: $state"
            }
            validateEpisode(episode)
            if (watchedEpisodeCount >= BackupV4Limits.MAX_WATCHED_EPISODES) {
                throw BackupExportFailure(BackupFailureKind.EXPORT_TOO_LARGE)
            }

            val coord = packEpisodeCoord(episode.season, episode.episode)
            val existingCoord = currentSeriesEpisodeIdToCoord.putIfAbsent(episode.tmdbId, coord)
            if (existingCoord != 0L) {
                val kind = if (existingCoord == coord) {
                    BackupFailureKind.DUPLICATE_IDENTITY
                } else {
                    BackupFailureKind.CONFLICTING_REFERENCE
                }
                throw BackupExportFailure(kind)
            }
            if (!currentSeriesCoords.add(coord)) {
                throw BackupExportFailure(BackupFailureKind.CONFLICTING_REFERENCE)
            }
            if (!seenEpisodeIds.add(episode.tmdbId)) {
                throw BackupExportFailure(BackupFailureKind.CONFLICTING_REFERENCE)
            }

            if (state == State.SERIES_OBJECT_OPEN) {
                writer.name("watchedEpisodes").beginArray()
                state = State.SERIES_EPISODES_OPEN
            }
            writer.beginObject()
            writer.name("tmdbId").value(episode.tmdbId)
            writer.name("season").value(episode.season)
            writer.name("episode").value(episode.episode)
            writer.name("watchedAt").value(BackupV4TimeCodec.formatUtcInstant(episode.watchedAt))
            writer.endObject()
            activeSeriesEpisodeCount++
            watchedEpisodeCount++
        }

        fun endSeries() = guarded {
            check(state == State.SERIES_OBJECT_OPEN || state == State.SERIES_EPISODES_OPEN) {
                "Invalid writer state: $state"
            }
            val header = checkNotNull(activeSeriesHeader)
            if (!header.hasDirectPersonalData() && activeSeriesEpisodeCount == 0) {
                throw BackupExportFailure(BackupFailureKind.VALIDATION)
            }
            if (state == State.SERIES_EPISODES_OPEN) {
                writer.endArray()
            }
            writer.endObject()
            activeSeriesHeader = null
            activeSeriesEpisodeCount = 0
            seriesCount++
            state = State.SERIES_LIST_OPEN
        }

        fun endSeriesList() = guarded {
            check(state == State.SERIES_LIST_OPEN) { "Invalid writer state: $state" }
            writer.endArray()
            state = State.AFTER_SERIES_LIST
        }

        fun finish(): BackupV4Preview = guarded {
            check(state == State.AFTER_SERIES_LIST) { "Invalid writer state: $state" }
            writer.endObject()
            writer.flush()
            bufferedStream.flush()
            state = State.FINISHED
            BackupV4Preview(
                schemaVersion = BACKUP_SCHEMA_VERSION_V4,
                exportedAt = exportedAt,
                movieCount = movieCount,
                seriesCount = seriesCount,
                libraryCount = libraryCount,
                favoriteCount = favoriteCount,
                watchedMovieCount = watchedMovieCount,
                completedSeriesCount = completedSeriesCount,
                abandonedSeriesCount = abandonedSeriesCount,
                watchedEpisodeCount = watchedEpisodeCount,
                ratingCount = ratingCount
            )
        }

        override fun close() {
            if (state == State.FINISHED) {
                writer.close()
            } else {
                try {
                    bufferedStream.close()
                } catch (_: IOException) {
                    // Best-effort cleanup after an incomplete or aborted export.
                }
            }
        }

        private fun writeRating(rating: BackupV4Rating) {
            writer.name("rating").beginObject()
            writer.name("value").value(rating.value)
            writer.name("ratedAt").value(BackupV4TimeCodec.formatUtcInstant(rating.ratedAt))
            if (rating.updatedAt != rating.ratedAt) {
                writer.name("updatedAt").value(BackupV4TimeCodec.formatUtcInstant(rating.updatedAt))
            }
            writer.endObject()
        }

        private fun validateMovie(movie: BackupV4Movie) {
            validateTmdbId(movie.tmdbId)
            validateTitle(movie.title)
            validateYear(movie.year)
            movie.addedAt?.let(::validateInstant)
            if (movie.favoriteAddedAt != null && !movie.favorite) {
                throw BackupExportFailure(BackupFailureKind.VALIDATION)
            }
            movie.favoriteAddedAt?.let(::validateInstant)
            if (movie.watchedDate != null && movie.watchedAt == null) {
                throw BackupExportFailure(BackupFailureKind.VALIDATION)
            }
            movie.watchedAt?.let(::validateInstant)
            movie.watchedDate?.let(::validateDate)
            movie.rating?.let(::validateRating)
            if (!movie.hasPersonalData()) throw BackupExportFailure(BackupFailureKind.VALIDATION)
        }

        private fun validateSeriesHeader(header: BackupV4SeriesHeader) {
            validateTmdbId(header.tmdbId)
            validateTitle(header.title)
            validateYear(header.year)
            header.addedAt?.let(::validateInstant)
            if (header.favoriteAddedAt != null && !header.favorite) {
                throw BackupExportFailure(BackupFailureKind.VALIDATION)
            }
            header.favoriteAddedAt?.let(::validateInstant)
            if (header.watchedDate != null && header.completedAt == null) {
                throw BackupExportFailure(BackupFailureKind.VALIDATION)
            }
            header.completedAt?.let(::validateInstant)
            header.watchedDate?.let(::validateDate)
            if (header.abandoned && header.addedAt == null) {
                throw BackupExportFailure(BackupFailureKind.VALIDATION)
            }
            header.rating?.let(::validateRating)
        }

        private fun validateEpisode(episode: BackupV4WatchedEpisode) {
            validateTmdbId(episode.tmdbId)
            if (episode.season < 0 || episode.episode <= 0) {
                throw BackupExportFailure(BackupFailureKind.VALIDATION)
            }
            validateInstant(episode.watchedAt)
        }

        private fun validateRating(rating: BackupV4Rating) {
            if (rating.value !in BackupV4Limits.MIN_RATING..BackupV4Limits.MAX_RATING) {
                throw BackupExportFailure(BackupFailureKind.VALIDATION)
            }
            validateInstant(rating.ratedAt)
            validateInstant(rating.updatedAt)
            if (rating.updatedAt.isBefore(rating.ratedAt)) {
                throw BackupExportFailure(BackupFailureKind.VALIDATION)
            }
        }

        private fun writeAliases(aliases: List<Long>, seen: PositiveLongHashSet) {
            if (aliases.isEmpty()) return
            writer.name("tmdbAliases").beginArray()
            for (id in aliases) {
                if (++aliasCount >
                    BackupV4Limits.MAX_ALIASES
                ) {
                    throw BackupExportFailure(BackupFailureKind.EXPORT_TOO_LARGE)
                }
                validateTmdbId(id)
                if (!seen.add(id)) throw BackupExportFailure(BackupFailureKind.CONFLICTING_REFERENCE)
                writer.value(id)
            }
            writer.endArray()
        }

        private fun validateTmdbId(id: Long) {
            if (id !in 1L..BackupV4Limits.MAX_TMDB_ID) {
                throw BackupExportFailure(BackupFailureKind.VALIDATION)
            }
        }

        private fun validateTitle(title: String) {
            if (title.isBlank()) throw BackupExportFailure(BackupFailureKind.VALIDATION)
            if (title.length > BackupV4Limits.MAX_TITLE_LENGTH) {
                throw BackupExportFailure(BackupFailureKind.EXPORT_TOO_LARGE)
            }
        }

        private fun validateYear(year: Int?) {
            if (year != null && year !in BackupV4Limits.MIN_YEAR..BackupV4Limits.MAX_YEAR) {
                throw BackupExportFailure(BackupFailureKind.VALIDATION)
            }
        }

        private fun validateInstant(instant: Instant) {
            if (!BackupV4TimeCodec.isPortableInstant(instant)) {
                throw BackupExportFailure(BackupFailureKind.VALIDATION)
            }
        }

        private fun validateDate(date: java.time.LocalDate) {
            if (!BackupV4TimeCodec.isPortableDate(date)) {
                throw BackupExportFailure(BackupFailureKind.VALIDATION)
            }
        }

        private inline fun <T> guarded(block: () -> T): T = try {
            block()
        } catch (failure: BackupExportFailure) {
            state = State.FAILED
            throw failure
        } catch (failure: IOException) {
            state = State.FAILED
            throw failure
        } catch (failure: RuntimeException) {
            state = State.FAILED
            throw failure
        }
    }

    private class NonClosingOutputStream(target: OutputStream) : FilterOutputStream(target) {
        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)

        override fun close() = out.flush()
    }

    private class ByteLimitOutputStream(private val target: OutputStream, private val maxBytes: Long) : OutputStream() {
        var writtenBytes: Long = 0L
            private set

        override fun write(value: Int) {
            ensureRoom(1)
            target.write(value)
            writtenBytes++
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            ensureRoom(length)
            target.write(buffer, offset, length)
            writtenBytes += length
        }

        override fun flush() = target.flush()

        override fun close() = target.close()

        private fun ensureRoom(additionalBytes: Int) {
            if (additionalBytes < 0 || writtenBytes + additionalBytes > maxBytes) {
                throw BackupExportFailure(BackupFailureKind.EXPORT_TOO_LARGE)
            }
        }
    }
}
