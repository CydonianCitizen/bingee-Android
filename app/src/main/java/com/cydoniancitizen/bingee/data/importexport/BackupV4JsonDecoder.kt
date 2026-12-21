package com.cydoniancitizen.bingee.data.importexport

import com.google.gson.JsonIOException
import com.google.gson.JsonParseException
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.MalformedJsonException
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Streaming strict decoder and validator for Backup JSON v4.
 *
 * Processes UTF-8 JSON incrementally without materializing full title or episode lists,
 * rejects duplicate property names everywhere, enforces cross-field and identity invariants
 * using primitive unboxed hash tables, and produces a [BackupV4Preview] with zero DB writes.
 */
internal object BackupV4JsonDecoder {
    fun decode(
        input: InputStream,
        today: LocalDate,
        now: Instant,
        currentLibraryCount: Int = 0,
        maxBytes: Long = BackupV4Limits.MAX_BACKUP_BYTES
    ): BackupV4DecodeResult = runDecode {
        val reader = openStrictReader(input, maxBytes)
        DecoderSession(reader, currentLibraryCount, visitor = null, seriesTmdbIdSink = null).readDocument()
    }

    /**
     * Two-pass streaming decode from a re-openable source (such as a private file or [ByteArray]).
     *
     * Pass 1 validates the entire document and emits movies and series headers without buffering
     * per-series episodes. Pass 2 (run only when [visitor] is non-null and watched episodes exist)
     * streams watched episodes directly regardless of JSON property ordering (including when
     * `watchedEpisodes` precedes `tmdbId` or `title`).
     */
    fun decode(
        openInput: () -> InputStream,
        today: LocalDate,
        now: Instant,
        currentLibraryCount: Int = 0,
        maxBytes: Long = BackupV4Limits.MAX_BACKUP_BYTES,
        visitor: BackupV4RecordVisitor? = null
    ): BackupV4DecodeResult = runDecode {
        val seriesTmdbIds = if (visitor != null) LongList() else null
        val preview = openInput().use { stream ->
            val reader = openStrictReader(stream, maxBytes)
            DecoderSession(reader, currentLibraryCount, visitor, seriesTmdbIds).readDocument()
        }
        if (visitor != null && seriesTmdbIds != null) {
            if (preview.watchedEpisodeCount > 0) {
                openInput().use { stream ->
                    val reader = openStrictReader(stream, maxBytes)
                    streamWatchedEpisodesPass(reader, seriesTmdbIds, visitor)
                }
            } else {
                for (index in 0 until seriesTmdbIds.size) {
                    visitor.onSeriesEpisodesEnd(index, seriesTmdbIds[index], 0)
                }
            }
        }
        preview
    }

    fun decode(
        bytes: ByteArray,
        today: LocalDate,
        now: Instant,
        currentLibraryCount: Int = 0,
        maxBytes: Long = BackupV4Limits.MAX_BACKUP_BYTES,
        visitor: BackupV4RecordVisitor? = null
    ): BackupV4DecodeResult {
        if (bytes.size.toLong() > maxBytes) {
            return BackupV4DecodeResult.Failure(BackupParseFailure(BackupFailureKind.TOO_LARGE))
        }
        return if (visitor == null) {
            decode(bytes.inputStream(), today, now, currentLibraryCount, maxBytes)
        } else {
            decode({ bytes.inputStream() }, today, now, currentLibraryCount, maxBytes, visitor)
        }
    }

    /**
     * Streams an already-validated [StagedBackupFile] into [sink] in two bounded-memory passes
     * (Pass A: movies & series headers; Pass B: watched episodes when [expectedWatchedEpisodeCount] > 0),
     * verifying the exact byte length and SHA-256 digest of every pass before returning.
     */
    suspend fun streamVerifiedForRestore(
        staged: StagedBackupFile,
        expectedMovieCount: Int,
        expectedSeriesCount: Int,
        expectedWatchedEpisodeCount: Int,
        sink: BackupV4RestoreSink
    ) {
        // Pass A: movies and series headers (skipping watchedEpisodes with O(1) memory).
        var moviesSeen = 0
        var seriesSeen = 0
        runVerifiedPass(staged) { reader ->
            if (reader.peek() != JsonToken.BEGIN_OBJECT) problem(BackupFailureKind.INVALID_STRUCTURE)
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "movies" -> {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            currentCoroutineContext().ensureActive()
                            sink.onMovie(readMovieForRestore(reader))
                            moviesSeen++
                        }
                        reader.endArray()
                    }
                    "series" -> {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            currentCoroutineContext().ensureActive()
                            val header = readSeriesHeaderSkippingEpisodes(reader)
                            sink.onSeriesHeader(seriesSeen, header)
                            seriesSeen++
                        }
                        reader.endArray()
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            if (reader.peek() != JsonToken.END_DOCUMENT) problem(BackupFailureKind.MALFORMED_JSON)
        }
        if (moviesSeen != expectedMovieCount || seriesSeen != expectedSeriesCount) {
            throw BackupParseFailure(BackupFailureKind.INTEGRITY_MISMATCH)
        }
        sink.onHeadersComplete()

        if (expectedWatchedEpisodeCount == 0) return

        // Pass B: watched episodes streamed directly by series index (O(1) memory regardless of property order).
        var episodesSeen = 0
        var passBSeriesSeen = 0
        runVerifiedPass(staged) { reader ->
            if (reader.peek() != JsonToken.BEGIN_OBJECT) problem(BackupFailureKind.INVALID_STRUCTURE)
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "series" -> {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            val seriesIndex = passBSeriesSeen++
                            reader.beginObject()
                            while (reader.hasNext()) {
                                if (reader.nextName() == "watchedEpisodes") {
                                    reader.beginArray()
                                    while (reader.hasNext()) {
                                        if ((episodesSeen and 0xFF) == 0) currentCoroutineContext().ensureActive()
                                        sink.onWatchedEpisode(seriesIndex, readEpisodeForRestore(reader))
                                        episodesSeen++
                                    }
                                    reader.endArray()
                                } else {
                                    reader.skipValue()
                                }
                            }
                            reader.endObject()
                            sink.onSeriesEpisodesComplete(seriesIndex)
                        }
                        reader.endArray()
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            if (reader.peek() != JsonToken.END_DOCUMENT) problem(BackupFailureKind.MALFORMED_JSON)
        }
        if (passBSeriesSeen != expectedSeriesCount || episodesSeen != expectedWatchedEpisodeCount) {
            throw BackupParseFailure(BackupFailureKind.INTEGRITY_MISMATCH)
        }
        sink.onAllEpisodesComplete()
    }

    private suspend inline fun runVerifiedPass(staged: StagedBackupFile, block: (JsonReader) -> Unit) {
        if (!staged.file.isFile || staged.file.length() != staged.byteCount) {
            throw BackupParseFailure(BackupFailureKind.INTEGRITY_MISMATCH)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val counting = CountingByteLimitInputStream(
            BufferedInputStream(FileInputStream(staged.file), STREAM_BUFFER_BYTES),
            staged.byteCount
        )
        val digestStream = DigestInputStream(counting, digest)
        digestStream.use { stream ->
            val utf8Decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val reader = JsonReader(BackupTokenReader(InputStreamReader(stream, utf8Decoder)))
            reader.strictness = Strictness.STRICT
            block(reader)
            // Drain any remaining bytes to EOF (if any) so the digest covers 100% of the file.
            val drain = ByteArray(1024)
            while (stream.read(drain) > 0) {
                // Intentionally empty.
            }
        }
        if (counting.bytesRead != staged.byteCount || digest.digest().toHexLower() != staged.sha256Hex) {
            throw BackupParseFailure(BackupFailureKind.INTEGRITY_MISMATCH)
        }
    }

    private fun openStrictReader(input: InputStream, maxBytes: Long): JsonReader {
        val bounded = ByteLimitInputStream(input, maxBytes.coerceAtLeast(0L))
        val utf8Decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return JsonReader(BackupTokenReader(InputStreamReader(bounded, utf8Decoder))).apply {
            strictness = Strictness.STRICT
        }
    }

    private inline fun runDecode(block: () -> BackupV4Preview): BackupV4DecodeResult = try {
        BackupV4DecodeResult.Success(block())
    } catch (failure: BackupParseFailure) {
        BackupV4DecodeResult.Failure(failure)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: CharacterCodingException) {
        BackupV4DecodeResult.Failure(BackupParseFailure(BackupFailureKind.INVALID_UTF8))
    } catch (_: EOFException) {
        BackupV4DecodeResult.Failure(BackupParseFailure(BackupFailureKind.MALFORMED_JSON))
    } catch (_: MalformedJsonException) {
        BackupV4DecodeResult.Failure(BackupParseFailure(BackupFailureKind.MALFORMED_JSON))
    } catch (failure: JsonIOException) {
        val kind = when (failure.cause) {
            is CharacterCodingException -> BackupFailureKind.INVALID_UTF8
            else -> BackupFailureKind.UNREADABLE
        }
        BackupV4DecodeResult.Failure(BackupParseFailure(kind))
    } catch (_: JsonParseException) {
        BackupV4DecodeResult.Failure(BackupParseFailure(BackupFailureKind.MALFORMED_JSON))
    } catch (_: IOException) {
        BackupV4DecodeResult.Failure(BackupParseFailure(BackupFailureKind.UNREADABLE))
    } catch (_: Exception) {
        BackupV4DecodeResult.Failure(BackupParseFailure(BackupFailureKind.INVALID_STRUCTURE))
    }

    private fun streamWatchedEpisodesPass(reader: JsonReader, seriesTmdbIds: LongList, visitor: BackupV4RecordVisitor) {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) problem(BackupFailureKind.INVALID_STRUCTURE)
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "series" -> {
                    var seriesIndex = 0
                    reader.beginArray()
                    while (reader.hasNext()) {
                        val currentIndex = seriesIndex++
                        val seriesTmdbId = seriesTmdbIds[currentIndex]
                        var count = 0
                        reader.beginObject()
                        while (reader.hasNext()) {
                            if (reader.nextName() == "watchedEpisodes") {
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    visitor.onWatchedEpisode(currentIndex, seriesTmdbId, readEpisodeForRestore(reader))
                                    count++
                                }
                                reader.endArray()
                            } else {
                                reader.skipValue()
                            }
                        }
                        reader.endObject()
                        visitor.onSeriesEpisodesEnd(currentIndex, seriesTmdbId, count)
                    }
                    reader.endArray()
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        if (reader.peek() != JsonToken.END_DOCUMENT) problem(BackupFailureKind.MALFORMED_JSON)
    }

    private fun readValidatedAliases(reader: JsonReader): List<Long> = buildList {
        reader.beginArray()
        while (reader.hasNext()) add(reader.nextLong())
        reader.endArray()
    }

    private fun readMovieForRestore(reader: JsonReader): BackupV4Movie {
        var aliases = emptyList<Long>()
        var tmdbId: Long? = null
        var title: String? = null
        var year: Int? = null
        var addedAt: Instant? = null
        var favorite = false
        var favoriteAddedAt: Instant? = null
        var watchedAt: Instant? = null
        var watchedDate: LocalDate? = null
        var rating: BackupV4Rating? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "tmdbId" -> tmdbId = reader.nextLong()
                "tmdbAliases" -> aliases = readValidatedAliases(reader)
                "title" -> title = reader.nextString()
                "year" -> year = reader.nextInt()
                "addedAt" -> addedAt = parseValidatedInstant(reader.nextString())
                "favorite" -> favorite = reader.nextBoolean()
                "favoriteAddedAt" -> favoriteAddedAt = parseValidatedInstant(reader.nextString())
                "watchedAt" -> watchedAt = parseValidatedInstant(reader.nextString())
                "watchedDate" -> watchedDate = parseValidatedDate(reader.nextString())
                "rating" -> rating = readRatingForRestore(reader)
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return BackupV4Movie(
            tmdbId = tmdbId ?: problem(BackupFailureKind.INVALID_STRUCTURE),
            tmdbAliases = aliases,
            title = title ?: problem(BackupFailureKind.INVALID_STRUCTURE),
            year = year,
            addedAt = addedAt,
            favorite = favorite,
            favoriteAddedAt = favoriteAddedAt,
            watchedAt = watchedAt,
            watchedDate = watchedDate,
            rating = rating
        )
    }

    private fun readSeriesHeaderSkippingEpisodes(reader: JsonReader): BackupV4SeriesHeader {
        var aliases = emptyList<Long>()
        var tmdbId: Long? = null
        var title: String? = null
        var year: Int? = null
        var addedAt: Instant? = null
        var favorite = false
        var favoriteAddedAt: Instant? = null
        var completedAt: Instant? = null
        var watchedDate: LocalDate? = null
        var abandoned = false
        var rating: BackupV4Rating? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "tmdbId" -> tmdbId = reader.nextLong()
                "tmdbAliases" -> aliases = readValidatedAliases(reader)
                "title" -> title = reader.nextString()
                "year" -> year = reader.nextInt()
                "addedAt" -> addedAt = parseValidatedInstant(reader.nextString())
                "favorite" -> favorite = reader.nextBoolean()
                "favoriteAddedAt" -> favoriteAddedAt = parseValidatedInstant(reader.nextString())
                "completedAt" -> completedAt = parseValidatedInstant(reader.nextString())
                "watchedDate" -> watchedDate = parseValidatedDate(reader.nextString())
                "abandoned" -> abandoned = reader.nextBoolean()
                "rating" -> rating = readRatingForRestore(reader)
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return BackupV4SeriesHeader(
            tmdbId = tmdbId ?: problem(BackupFailureKind.INVALID_STRUCTURE),
            tmdbAliases = aliases,
            title = title ?: problem(BackupFailureKind.INVALID_STRUCTURE),
            year = year,
            addedAt = addedAt,
            favorite = favorite,
            favoriteAddedAt = favoriteAddedAt,
            completedAt = completedAt,
            watchedDate = watchedDate,
            abandoned = abandoned,
            rating = rating
        )
    }

    private fun readEpisodeForRestore(reader: JsonReader): BackupV4WatchedEpisode {
        var tmdbId: Long? = null
        var season: Int? = null
        var episode: Int? = null
        var watchedAt: Instant? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "tmdbId" -> tmdbId = reader.nextLong()
                "season" -> season = reader.nextInt()
                "episode" -> episode = reader.nextInt()
                "watchedAt" -> watchedAt = parseValidatedInstant(reader.nextString())
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return BackupV4WatchedEpisode(
            tmdbId = tmdbId ?: problem(BackupFailureKind.INVALID_STRUCTURE),
            season = season ?: problem(BackupFailureKind.INVALID_STRUCTURE),
            episode = episode ?: problem(BackupFailureKind.INVALID_STRUCTURE),
            watchedAt = watchedAt ?: problem(BackupFailureKind.INVALID_STRUCTURE)
        )
    }

    private fun readRatingForRestore(reader: JsonReader): BackupV4Rating {
        var value: Int? = null
        var ratedAt: Instant? = null
        var updatedAt: Instant? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "value" -> value = reader.nextInt()
                "ratedAt" -> ratedAt = parseValidatedInstant(reader.nextString())
                "updatedAt" -> updatedAt = parseValidatedInstant(reader.nextString())
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        val resolvedRatedAt = ratedAt ?: problem(BackupFailureKind.INVALID_STRUCTURE)
        return BackupV4Rating(
            value = value ?: problem(BackupFailureKind.INVALID_STRUCTURE),
            ratedAt = resolvedRatedAt,
            updatedAt = updatedAt ?: resolvedRatedAt
        )
    }

    private fun parseValidatedInstant(raw: String): Instant =
        BackupV4TimeCodec.parseUtcInstantOrNull(raw) ?: problem(BackupFailureKind.VALIDATION)

    private fun parseValidatedDate(raw: String): LocalDate =
        BackupV4TimeCodec.parseLocalDateOrNull(raw) ?: problem(BackupFailureKind.VALIDATION)

    private class DecoderSession(
        private val reader: JsonReader,
        private val currentLibraryCount: Int,
        private val visitor: BackupV4RecordVisitor?,
        private val seriesTmdbIdSink: LongList?
    ) {
        private var aliasCount = 0
        private val seenMovieIds = PositiveLongHashSet()
        private val seenSeriesIds = PositiveLongHashSet()
        private val seenEpisodeIds = PositiveLongHashSet()
        private val currentSeriesEpisodeIdToCoord = PositiveLongLongMap()
        private val currentSeriesCoords = PositiveLongHashSet()

        private var exportedAt: Instant? = null

        private var movieCount = 0
        private var seriesCount = 0
        private var libraryCount = 0
        private var favoriteCount = 0
        private var watchedMovieCount = 0
        private var completedSeriesCount = 0
        private var abandonedSeriesCount = 0
        private var watchedEpisodeCount = 0
        private var ratingCount = 0

        fun readDocument(): BackupV4Preview {
            val firstToken = try {
                reader.peek()
            } catch (_: EOFException) {
                problem(BackupFailureKind.MALFORMED_JSON)
            }
            if (firstToken != JsonToken.BEGIN_OBJECT) problem(BackupFailureKind.INVALID_STRUCTURE)

            var seenKnown = 0
            var unknownKeys: HashSet<String>? = null
            var propertyCount = 0

            var formatId: String? = null
            var schemaVersion: Int? = null
            var hasMovies = false
            var hasSeries = false

            reader.beginObject()
            while (reader.hasNext()) {
                if (++propertyCount > BackupV4Limits.MAX_OBJECT_PROPERTIES) {
                    problem(BackupFailureKind.TOO_LARGE)
                }
                val name = readBoundedKey()
                when (name) {
                    "formatId" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 0)
                        val value = readStrictString(BackupV4Limits.MAX_KEY_LENGTH)
                        if (value != BACKUP_FORMAT_ID) problem(BackupFailureKind.WRONG_FORMAT)
                        formatId = value
                    }
                    "schemaVersion" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 1)
                        val version = readVersionInt()
                        if (version != BACKUP_SCHEMA_VERSION_V4) problem(BackupFailureKind.UNSUPPORTED_VERSION)
                        schemaVersion = version
                    }
                    "exportedAt" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 2)
                        val parsed = readStrictInstant()
                        exportedAt = parsed
                    }
                    "movies" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 3)
                        readMoviesArray()
                        hasMovies = true
                    }
                    "series" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 4)
                        readSeriesArray()
                        hasSeries = true
                    }
                    else -> {
                        unknownKeys = markUniqueUnknownKey(unknownKeys, name)
                        skipUnknownValue()
                    }
                }
            }
            reader.endObject()
            if (reader.peek() != JsonToken.END_DOCUMENT) problem(BackupFailureKind.MALFORMED_JSON)

            if (formatId == null || schemaVersion == null || exportedAt == null || !hasMovies || !hasSeries) {
                problem(BackupFailureKind.INVALID_STRUCTURE)
            }
            val finalExportedAt = checkNotNull(exportedAt)

            return BackupV4Preview(
                schemaVersion = checkNotNull(schemaVersion),
                exportedAt = finalExportedAt,
                movieCount = movieCount,
                seriesCount = seriesCount,
                libraryCount = libraryCount,
                favoriteCount = favoriteCount,
                watchedMovieCount = watchedMovieCount,
                completedSeriesCount = completedSeriesCount,
                abandonedSeriesCount = abandonedSeriesCount,
                watchedEpisodeCount = watchedEpisodeCount,
                ratingCount = ratingCount,
                currentLibraryCount = currentLibraryCount
            )
        }

        private fun readMoviesArray() {
            if (reader.peek() != JsonToken.BEGIN_ARRAY) problem(BackupFailureKind.INVALID_STRUCTURE)
            reader.beginArray()
            while (reader.hasNext()) {
                if (movieCount + seriesCount >= BackupV4Limits.MAX_TITLES) {
                    problem(BackupFailureKind.TOO_LARGE)
                }
                val movie = readMovie()
                if (!seenMovieIds.add(movie.tmdbId)) problem(BackupFailureKind.DUPLICATE_IDENTITY)
                for (alias in movie.tmdbAliases) {
                    if (!seenMovieIds.add(
                            alias
                        )
                    ) {
                        problem(BackupFailureKind.CONFLICTING_REFERENCE)
                    }
                }
                movieCount++
                if (movie.addedAt != null) libraryCount++
                if (movie.favorite) favoriteCount++
                if (movie.watchedAt != null) watchedMovieCount++
                if (movie.rating != null) ratingCount++
                visitor?.onMovie(movie)
            }
            reader.endArray()
        }

        private fun readMovie(): BackupV4Movie {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) problem(BackupFailureKind.INVALID_STRUCTURE)
            var seenKnown = 0
            var unknownKeys: HashSet<String>? = null
            var propertyCount = 0

            var aliases = emptyList<Long>()
            var tmdbId: Long? = null
            var title: String? = null
            var year: Int? = null
            var addedAt: Instant? = null
            var favorite = false
            var favoriteAddedAt: Instant? = null
            var watchedAt: Instant? = null
            var watchedDate: LocalDate? = null
            var rating: BackupV4Rating? = null

            reader.beginObject()
            while (reader.hasNext()) {
                if (++propertyCount > BackupV4Limits.MAX_OBJECT_PROPERTIES) problem(BackupFailureKind.TOO_LARGE)
                val name = readBoundedKey()
                when (name) {
                    "tmdbAliases" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 12)
                        aliases = readAliases()
                    }
                    "tmdbId" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 0)
                        tmdbId = readTmdbId()
                    }
                    "title" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 1)
                        title = readNonBlankTitle()
                    }
                    "year" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 2)
                        year = readYear()
                    }
                    "addedAt" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 3)
                        addedAt = readStrictInstant()
                    }
                    "favorite" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 4)
                        favorite = readStrictBoolean()
                    }
                    "favoriteAddedAt" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 5)
                        favoriteAddedAt = readStrictInstant()
                    }
                    "watchedAt" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 6)
                        watchedAt = readStrictInstant()
                    }
                    "watchedDate" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 7)
                        watchedDate = readStrictLocalDate()
                    }
                    "rating" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 8)
                        rating = readRating()
                    }
                    else -> {
                        unknownKeys = markUniqueUnknownKey(unknownKeys, name)
                        skipUnknownValue()
                    }
                }
            }
            reader.endObject()

            val id = tmdbId ?: problem(BackupFailureKind.INVALID_STRUCTURE)
            val resolvedTitle = title ?: problem(BackupFailureKind.INVALID_STRUCTURE)
            if (favoriteAddedAt != null && !favorite) problem(BackupFailureKind.VALIDATION)
            if (watchedDate != null && watchedAt == null) problem(BackupFailureKind.VALIDATION)

            val movie = BackupV4Movie(
                tmdbId = id,
                tmdbAliases = aliases,
                title = resolvedTitle,
                year = year,
                addedAt = addedAt,
                favorite = favorite,
                favoriteAddedAt = favoriteAddedAt,
                watchedAt = watchedAt,
                watchedDate = watchedDate,
                rating = rating
            )
            if (!movie.hasPersonalData()) problem(BackupFailureKind.VALIDATION)
            return movie
        }

        private fun readSeriesArray() {
            if (reader.peek() != JsonToken.BEGIN_ARRAY) problem(BackupFailureKind.INVALID_STRUCTURE)
            reader.beginArray()
            while (reader.hasNext()) {
                if (movieCount + seriesCount >= BackupV4Limits.MAX_TITLES) {
                    problem(BackupFailureKind.TOO_LARGE)
                }
                readSeries()
            }
            reader.endArray()
        }

        private fun readSeries() {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) problem(BackupFailureKind.INVALID_STRUCTURE)
            currentSeriesEpisodeIdToCoord.clear()
            currentSeriesCoords.clear()

            var seenKnown = 0
            var unknownKeys: HashSet<String>? = null
            var propertyCount = 0

            var aliases = emptyList<Long>()
            var tmdbId: Long? = null
            var title: String? = null
            var year: Int? = null
            var addedAt: Instant? = null
            var favorite = false
            var favoriteAddedAt: Instant? = null
            var completedAt: Instant? = null
            var watchedDate: LocalDate? = null
            var abandoned = false
            var rating: BackupV4Rating? = null
            var seriesEpisodeCount = 0

            reader.beginObject()
            while (reader.hasNext()) {
                if (++propertyCount > BackupV4Limits.MAX_OBJECT_PROPERTIES) problem(BackupFailureKind.TOO_LARGE)
                val name = readBoundedKey()
                when (name) {
                    "tmdbAliases" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 12)
                        aliases = readAliases()
                    }
                    "tmdbId" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 0)
                        tmdbId = readTmdbId()
                    }
                    "title" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 1)
                        title = readNonBlankTitle()
                    }
                    "year" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 2)
                        year = readYear()
                    }
                    "addedAt" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 3)
                        addedAt = readStrictInstant()
                    }
                    "favorite" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 4)
                        favorite = readStrictBoolean()
                    }
                    "favoriteAddedAt" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 5)
                        favoriteAddedAt = readStrictInstant()
                    }
                    "completedAt" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 6)
                        completedAt = readStrictInstant()
                    }
                    "watchedDate" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 7)
                        watchedDate = readStrictLocalDate()
                    }
                    "abandoned" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 8)
                        abandoned = readStrictBoolean()
                    }
                    "rating" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 9)
                        rating = readRating()
                    }
                    "watchedEpisodes" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 10)
                        seriesEpisodeCount = readWatchedEpisodesArray()
                    }
                    else -> {
                        unknownKeys = markUniqueUnknownKey(unknownKeys, name)
                        skipUnknownValue()
                    }
                }
            }
            reader.endObject()

            val id = tmdbId ?: problem(BackupFailureKind.INVALID_STRUCTURE)
            val resolvedTitle = title ?: problem(BackupFailureKind.INVALID_STRUCTURE)
            if (favoriteAddedAt != null && !favorite) problem(BackupFailureKind.VALIDATION)
            if (watchedDate != null && completedAt == null) problem(BackupFailureKind.VALIDATION)
            if (abandoned && addedAt == null) problem(BackupFailureKind.VALIDATION)

            val header = BackupV4SeriesHeader(
                tmdbId = id,
                tmdbAliases = aliases,
                title = resolvedTitle,
                year = year,
                addedAt = addedAt,
                favorite = favorite,
                favoriteAddedAt = favoriteAddedAt,
                completedAt = completedAt,
                watchedDate = watchedDate,
                abandoned = abandoned,
                rating = rating
            )
            if (!header.hasDirectPersonalData() && seriesEpisodeCount == 0) {
                problem(BackupFailureKind.VALIDATION)
            }
            if (!seenSeriesIds.add(id)) problem(BackupFailureKind.DUPLICATE_IDENTITY)
            for (alias in aliases) if (!seenSeriesIds.add(alias)) problem(BackupFailureKind.CONFLICTING_REFERENCE)

            val seriesIndex = seriesCount
            seriesCount++
            if (addedAt != null) libraryCount++
            if (favorite) favoriteCount++
            if (completedAt != null) completedSeriesCount++
            if (abandoned) abandonedSeriesCount++
            if (rating != null) ratingCount++

            seriesTmdbIdSink?.add(id)
            visitor?.onSeriesHeader(seriesIndex, header)
        }

        private fun readWatchedEpisodesArray(): Int {
            if (reader.peek() != JsonToken.BEGIN_ARRAY) problem(BackupFailureKind.INVALID_STRUCTURE)
            var count = 0
            reader.beginArray()
            while (reader.hasNext()) {
                if (watchedEpisodeCount >= BackupV4Limits.MAX_WATCHED_EPISODES) {
                    problem(BackupFailureKind.TOO_LARGE)
                }
                val episode = readWatchedEpisode()
                val coord = packEpisodeCoord(episode.season, episode.episode)
                val existingCoord = currentSeriesEpisodeIdToCoord.putIfAbsent(episode.tmdbId, coord)
                if (existingCoord != 0L) {
                    problem(
                        if (existingCoord == coord) {
                            BackupFailureKind.DUPLICATE_IDENTITY
                        } else {
                            BackupFailureKind.CONFLICTING_REFERENCE
                        }
                    )
                }
                if (!currentSeriesCoords.add(coord)) problem(BackupFailureKind.CONFLICTING_REFERENCE)
                if (!seenEpisodeIds.add(episode.tmdbId)) problem(BackupFailureKind.CONFLICTING_REFERENCE)
                watchedEpisodeCount++
                count++
            }
            reader.endArray()
            return count
        }

        private fun readWatchedEpisode(): BackupV4WatchedEpisode {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) problem(BackupFailureKind.INVALID_STRUCTURE)
            var seenKnown = 0
            var unknownKeys: HashSet<String>? = null
            var propertyCount = 0

            var tmdbId: Long? = null
            var season: Int? = null
            var episode: Int? = null
            var watchedAt: Instant? = null

            reader.beginObject()
            while (reader.hasNext()) {
                if (++propertyCount > BackupV4Limits.MAX_OBJECT_PROPERTIES) problem(BackupFailureKind.TOO_LARGE)
                val name = readBoundedKey()
                when (name) {
                    "tmdbId" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 0)
                        tmdbId = readTmdbId()
                    }
                    "season" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 1)
                        season = readSeasonNumber()
                    }
                    "episode" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 2)
                        episode = readEpisodeNumber()
                    }
                    "watchedAt" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 3)
                        watchedAt = readStrictInstant()
                    }
                    else -> {
                        unknownKeys = markUniqueUnknownKey(unknownKeys, name)
                        skipUnknownValue()
                    }
                }
            }
            reader.endObject()

            return BackupV4WatchedEpisode(
                tmdbId = tmdbId ?: problem(BackupFailureKind.INVALID_STRUCTURE),
                season = season ?: problem(BackupFailureKind.INVALID_STRUCTURE),
                episode = episode ?: problem(BackupFailureKind.INVALID_STRUCTURE),
                watchedAt = watchedAt ?: problem(BackupFailureKind.INVALID_STRUCTURE)
            )
        }

        private fun readRating(): BackupV4Rating {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) problem(BackupFailureKind.INVALID_STRUCTURE)
            var seenKnown = 0
            var unknownKeys: HashSet<String>? = null
            var propertyCount = 0

            var value: Int? = null
            var ratedAt: Instant? = null
            var updatedAt: Instant? = null

            reader.beginObject()
            while (reader.hasNext()) {
                if (++propertyCount > BackupV4Limits.MAX_OBJECT_PROPERTIES) problem(BackupFailureKind.TOO_LARGE)
                val name = readBoundedKey()
                when (name) {
                    "value" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 0)
                        value = readRatingValue()
                    }
                    "ratedAt" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 1)
                        ratedAt = readStrictInstant()
                    }
                    "updatedAt" -> {
                        seenKnown = markUniqueKey(seenKnown, 1 shl 2)
                        updatedAt = readStrictInstant()
                    }
                    else -> {
                        unknownKeys = markUniqueUnknownKey(unknownKeys, name)
                        skipUnknownValue()
                    }
                }
            }
            reader.endObject()

            val ratingValue = value ?: problem(BackupFailureKind.INVALID_STRUCTURE)
            val resolvedRatedAt = ratedAt ?: problem(BackupFailureKind.INVALID_STRUCTURE)
            val resolvedUpdatedAt = updatedAt ?: resolvedRatedAt
            if (resolvedUpdatedAt.isBefore(resolvedRatedAt)) problem(BackupFailureKind.VALIDATION)
            return BackupV4Rating(ratingValue, resolvedRatedAt, resolvedUpdatedAt)
        }

        private fun readBoundedKey(): String {
            val key = reader.nextName()
            if (key.length > BackupV4Limits.MAX_KEY_LENGTH) problem(BackupFailureKind.TOO_LARGE)
            return key
        }

        private fun readStrictString(maxLength: Int): String {
            if (reader.peek() != JsonToken.STRING) problem(BackupFailureKind.INVALID_STRUCTURE)
            val value = reader.nextString()
            if (value.length > maxLength) problem(BackupFailureKind.TOO_LARGE)
            return value
        }

        private fun readNonBlankTitle(): String {
            val value = readStrictString(BackupV4Limits.MAX_TITLE_LENGTH)
            if (value.isBlank()) problem(BackupFailureKind.VALIDATION)
            return value
        }

        private fun readStrictBoolean(): Boolean {
            if (reader.peek() != JsonToken.BOOLEAN) problem(BackupFailureKind.INVALID_STRUCTURE)
            return reader.nextBoolean()
        }

        private fun readStrictInstant(): Instant {
            val raw = readStrictString(BackupV4Limits.MAX_TIMESTAMP_LENGTH)
            return BackupV4TimeCodec.parseUtcInstantOrNull(raw) ?: problem(BackupFailureKind.VALIDATION)
        }

        private fun readStrictLocalDate(): LocalDate {
            val raw = readStrictString(BackupV4Limits.MAX_DATE_LENGTH)
            return BackupV4TimeCodec.parseLocalDateOrNull(raw) ?: problem(BackupFailureKind.VALIDATION)
        }

        private fun readVersionInt(): Int {
            val raw = readRawIntegerToken()
            val parsed = parseStrictLongOrNull(raw) ?: problem(BackupFailureKind.UNSUPPORTED_VERSION)
            if (parsed !in Int.MIN_VALUE..Int.MAX_VALUE) problem(BackupFailureKind.UNSUPPORTED_VERSION)
            return parsed.toInt()
        }

        private fun readAliases(): List<Long> {
            if (reader.peek() != JsonToken.BEGIN_ARRAY) problem(BackupFailureKind.INVALID_STRUCTURE)
            reader.beginArray()
            val aliases = buildList {
                while (reader.hasNext()) {
                    if (++aliasCount > BackupV4Limits.MAX_ALIASES) problem(BackupFailureKind.TOO_LARGE)
                    add(readTmdbId())
                }
            }
            reader.endArray()
            return aliases
        }

        private fun readTmdbId(): Long {
            val raw = readRawIntegerToken()
            val parsed = parseStrictLongOrNull(raw) ?: problem(BackupFailureKind.VALIDATION)
            if (parsed !in 1L..BackupV4Limits.MAX_TMDB_ID) problem(BackupFailureKind.VALIDATION)
            return parsed
        }

        private fun readYear(): Int {
            val raw = readRawIntegerToken()
            val parsed = parseStrictLongOrNull(raw) ?: problem(BackupFailureKind.VALIDATION)
            if (parsed !in BackupV4Limits.MIN_YEAR.toLong()..BackupV4Limits.MAX_YEAR.toLong()) {
                problem(BackupFailureKind.VALIDATION)
            }
            return parsed.toInt()
        }

        private fun readRatingValue(): Int {
            val raw = readRawIntegerToken()
            val parsed = parseStrictLongOrNull(raw) ?: problem(BackupFailureKind.VALIDATION)
            if (parsed !in BackupV4Limits.MIN_RATING.toLong()..BackupV4Limits.MAX_RATING.toLong()) {
                problem(BackupFailureKind.VALIDATION)
            }
            return parsed.toInt()
        }

        private fun readSeasonNumber(): Int {
            val raw = readRawIntegerToken()
            val parsed = parseStrictLongOrNull(raw) ?: problem(BackupFailureKind.VALIDATION)
            if (parsed !in 0L..Int.MAX_VALUE.toLong()) problem(BackupFailureKind.VALIDATION)
            return parsed.toInt()
        }

        private fun readEpisodeNumber(): Int {
            val raw = readRawIntegerToken()
            val parsed = parseStrictLongOrNull(raw) ?: problem(BackupFailureKind.VALIDATION)
            if (parsed !in 1L..Int.MAX_VALUE.toLong()) problem(BackupFailureKind.VALIDATION)
            return parsed.toInt()
        }

        /**
         * Reads a JSON number token and verifies it is a pure integer literal (no fraction or exponent).
         * Non-integer JSON numbers fail with [BackupFailureKind.INVALID_STRUCTURE]; integer literals
         * that overflow signed 64-bit return their raw text so domain callers can map to VALIDATION.
         */
        private fun readRawIntegerToken(): String {
            if (reader.peek() != JsonToken.NUMBER) problem(BackupFailureKind.INVALID_STRUCTURE)
            val raw = reader.nextString()
            if (raw.length > BackupV4Limits.MAX_NUMBER_TOKEN_LENGTH) problem(BackupFailureKind.TOO_LARGE)
            if (raw == "-0") problem(BackupFailureKind.INVALID_STRUCTURE)
            val start = if (raw.startsWith('-')) 1 else 0
            if (start >= raw.length) problem(BackupFailureKind.INVALID_STRUCTURE)
            for (i in start until raw.length) {
                if (raw[i] !in '0'..'9') problem(BackupFailureKind.INVALID_STRUCTURE)
            }
            return raw
        }

        private fun parseStrictLongOrNull(raw: String): Long? = raw.toLongOrNull()

        /**
         * Skips an unknown forward-compatible JSON value while bounding depth, total nodes,
         * string length, property counts, and rejecting duplicate property names inside objects.
         */
        private fun skipUnknownValue() {
            var nodes = 0
            fun step(depth: Int) {
                if (depth > BackupV4Limits.MAX_UNKNOWN_DEPTH || ++nodes > BackupV4Limits.MAX_UNKNOWN_NODES) {
                    problem(BackupFailureKind.TOO_LARGE)
                }
                when (reader.peek()) {
                    JsonToken.BEGIN_OBJECT -> {
                        reader.beginObject()
                        val keys = HashSet<String>()
                        while (reader.hasNext()) {
                            if (keys.size >= BackupV4Limits.MAX_OBJECT_PROPERTIES) {
                                problem(BackupFailureKind.TOO_LARGE)
                            }
                            val name = readBoundedKey()
                            if (!keys.add(name)) problem(BackupFailureKind.INVALID_STRUCTURE)
                            step(depth + 1)
                        }
                        reader.endObject()
                    }
                    JsonToken.BEGIN_ARRAY -> {
                        reader.beginArray()
                        while (reader.hasNext()) step(depth + 1)
                        reader.endArray()
                    }
                    JsonToken.STRING -> {
                        val value = reader.nextString()
                        if (value.length > BackupV4Limits.MAX_TITLE_LENGTH) problem(BackupFailureKind.TOO_LARGE)
                    }
                    JsonToken.NUMBER -> {
                        val raw = reader.nextString()
                        if (raw.length > BackupV4Limits.MAX_NUMBER_TOKEN_LENGTH) problem(BackupFailureKind.TOO_LARGE)
                    }
                    JsonToken.BOOLEAN -> reader.nextBoolean()
                    JsonToken.NULL -> reader.nextNull()
                    JsonToken.END_OBJECT, JsonToken.END_ARRAY, JsonToken.END_DOCUMENT, JsonToken.NAME ->
                        problem(BackupFailureKind.INVALID_STRUCTURE)
                }
            }
            step(0)
        }

        private fun markUniqueKey(seenMask: Int, bit: Int): Int {
            if ((seenMask and bit) != 0) problem(BackupFailureKind.INVALID_STRUCTURE)
            return seenMask or bit
        }

        private fun markUniqueUnknownKey(existing: HashSet<String>?, key: String): HashSet<String> {
            val set = existing ?: HashSet()
            if (!set.add(key)) problem(BackupFailureKind.INVALID_STRUCTURE)
            return set
        }
    }

    private class ByteLimitInputStream(source: InputStream, private var remaining: Long) : FilterInputStream(source) {
        override fun read(): Int {
            val value = super.read()
            if (value >= 0) consume(1)
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            // Read at most one byte past the ceiling to distinguish exact-size from overflow.
            val allowed = if (remaining == Long.MAX_VALUE) {
                length
            } else {
                minOf(length.toLong(), remaining + 1L).toInt()
            }
            val count = super.read(buffer, offset, allowed)
            if (count > 0) consume(count)
            return count
        }

        private fun consume(count: Int) {
            if (count.toLong() > remaining) problem(BackupFailureKind.TOO_LARGE)
            remaining -= count.toLong()
        }
    }

    private class CountingByteLimitInputStream(source: InputStream, private val limit: Long) :
        FilterInputStream(source) {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val value = super.read()
            if (value >= 0) consume(1)
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val remaining = limit - bytesRead
            val allowed = minOf(length.toLong(), remaining + 1L).toInt()
            val count = super.read(buffer, offset, allowed)
            if (count > 0) consume(count)
            return count
        }

        private fun consume(count: Int) {
            bytesRead += count.toLong()
            if (bytesRead > limit) problem(BackupFailureKind.INTEGRITY_MISMATCH)
        }
    }

    private class LongList {
        private var data = LongArray(16)
        var size: Int = 0
            private set

        fun add(value: Long) {
            if (size == data.size) {
                data = data.copyOf(data.size shl 1)
            }
            data[size++] = value
        }

        operator fun get(index: Int): Long = data[index]
    }

    private const val STREAM_BUFFER_BYTES = 64 * 1024

    private fun problem(kind: BackupFailureKind): Nothing = throw BackupParseFailure(kind)
}
