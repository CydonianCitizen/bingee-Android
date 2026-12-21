package com.cydoniancitizen.bingee.data.importexport

import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.data.settings.AppLanguage
import com.cydoniancitizen.bingee.data.settings.AppTheme
import com.cydoniancitizen.bingee.data.settings.ProfileDisplayModes
import com.cydoniancitizen.bingee.data.settings.ProfileViewMode
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonIOException
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import com.google.gson.stream.MalformedJsonException
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.math.BigDecimal
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CancellationException

internal object BackupJsonCodec {
    fun encode(document: BackupDocument): ByteArray {
        ensureRestorableLimits(document.data)
        val normalizedDocument = document.withCanonicalTmdbRefs()
        val documentToWrite = if (normalizedDocument === document) {
            document
        } else {
            when (val validation = BackupValidator.validateForExport(normalizedDocument)) {
                is BackupValidationResult.Success -> validation.plan.document
                is BackupValidationResult.Failure -> throw BackupExportFailure(validation.failure.kind)
            }
        }
        val output = ByteArrayOutputStream(32 * 1024)
        JsonWriter(OutputStreamWriter(SizeLimitedOutputStream(output), StandardCharsets.UTF_8)).use { writer ->
            writer.serializeNulls = true
            writeDocument(writer, documentToWrite)
        }
        return output.toByteArray()
    }

    private fun ensureRestorableLimits(data: BackupData) {
        val tooMany = data.media.size > BackupLimits.MAX_MEDIA ||
            data.seasons.size > BackupLimits.MAX_SEASONS ||
            data.episodes.size > BackupLimits.MAX_EPISODES ||
            data.library.size > BackupLimits.MAX_MEDIA ||
            data.movieProgress.size > BackupLimits.MAX_MEDIA ||
            data.seriesProgress.size > BackupLimits.MAX_MEDIA ||
            data.abandonedSeries.size > BackupLimits.MAX_MEDIA ||
            data.episodeProgress.size > BackupLimits.MAX_EPISODES ||
            data.ratings.size > BackupLimits.MAX_MEDIA ||
            data.media.any { media ->
                media.externalRefs.size > BackupLimits.MAX_MEDIA ||
                    media.genres.size > BackupLimits.MAX_GENRES_PER_MEDIA
            }
        val textTooLarge = data.media.any { media ->
            !media.primaryRef.isRestorable() || media.externalRefs.any { !it.isRestorable() } ||
                exceedsStringLimit(media.title) || exceedsStringLimit(media.originalTitle) ||
                exceedsStringLimit(media.overview) || exceedsUrlLimit(media.posterUrl) ||
                media.genres.any { exceedsStringLimit(it.name) }
        } || data.seasons.any { season ->
            !season.mediaRef.isRestorable() || !season.externalRef.isRestorable() ||
                exceedsStringLimit(season.name) || exceedsStringLimit(season.overview) ||
                exceedsUrlLimit(season.posterUrl)
        } || data.episodes.any { episode ->
            !episode.seasonRef.isRestorable() || !episode.externalRef.isRestorable() ||
                exceedsStringLimit(episode.title) || exceedsStringLimit(episode.overview) ||
                exceedsUrlLimit(episode.stillUrl)
        } || data.library.any { !it.mediaRef.isRestorable() } ||
            data.movieProgress.any { !it.mediaRef.isRestorable() } ||
            data.seriesProgress.any { !it.mediaRef.isRestorable() } ||
            data.abandonedSeries.any { !it.mediaRef.isRestorable() } ||
            data.episodeProgress.any { !it.episodeRef.isRestorable() } ||
            data.ratings.any { !it.mediaRef.isRestorable() }
        if (tooMany || textTooLarge) throw BackupExportFailure()
    }

    private fun BackupRef.isRestorable(): Boolean = canonicalTmdbIdOrNull() != null

    private fun exceedsStringLimit(value: String?): Boolean = value != null && value.length > BackupLimits.MAX_STRING

    private fun exceedsUrlLimit(value: String?): Boolean = value != null && value.length > BackupLimits.MAX_URL

    private class SizeLimitedOutputStream(private val target: OutputStream) : OutputStream() {
        private var writtenBytes = 0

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
            if (additionalBytes < 0 || writtenBytes.toLong() + additionalBytes > MAX_BACKUP_BYTES) {
                throw BackupExportFailure()
            }
        }
    }

    fun parse(input: InputStream, maxBytes: Int = MAX_BACKUP_BYTES): BackupParseResult = try {
        val bounded = SizeLimitedInputStream(input, maxBytes.coerceIn(0, MAX_BACKUP_BYTES))
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val reader = JsonReader(BackupTokenReader(InputStreamReader(bounded, decoder)))
        // Match the leniency JsonParser previously used for the contents of the root.
        reader.strictness = Strictness.LENIENT
        readDocument(reader)
    } catch (failure: BackupParseFailure) {
        BackupParseResult.Failure(failure)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: CharacterCodingException) {
        BackupParseResult.Failure(BackupParseFailure(BackupFailureKind.INVALID_UTF8))
    } catch (_: EOFException) {
        BackupParseResult.Failure(BackupParseFailure(BackupFailureKind.MALFORMED_JSON))
    } catch (_: MalformedJsonException) {
        BackupParseResult.Failure(BackupParseFailure(BackupFailureKind.MALFORMED_JSON))
    } catch (failure: JsonIOException) {
        val kind = when (failure.cause) {
            is CharacterCodingException -> BackupFailureKind.INVALID_UTF8
            else -> BackupFailureKind.UNREADABLE
        }
        BackupParseResult.Failure(BackupParseFailure(kind))
    } catch (_: JsonParseException) {
        BackupParseResult.Failure(BackupParseFailure(BackupFailureKind.MALFORMED_JSON))
    } catch (_: IOException) {
        BackupParseResult.Failure(BackupParseFailure(BackupFailureKind.UNREADABLE))
    } catch (_: Exception) {
        BackupParseResult.Failure(BackupParseFailure(BackupFailureKind.INVALID_STRUCTURE))
    }

    fun parse(bytes: ByteArray): BackupParseResult {
        if (bytes.size > MAX_BACKUP_BYTES) {
            return BackupParseResult.Failure(BackupParseFailure(BackupFailureKind.TOO_LARGE))
        }
        return parse(bytes.inputStream())
    }

    private class SizeLimitedInputStream(source: InputStream, private var remaining: Int) : FilterInputStream(source) {
        override fun read(): Int {
            val value = super.read()
            if (value >= 0) consume(1)
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            // Read one extra byte to distinguish exact size from overflow.
            val count = super.read(buffer, offset, minOf(length, remaining + 1))
            if (count > 0) consume(count)
            return count
        }

        private fun consume(count: Int) {
            if (count > remaining) problem(BackupFailureKind.TOO_LARGE)
            remaining -= count
        }
    }

    private fun writeDocument(writer: JsonWriter, document: BackupDocument) {
        writer.beginObject()
        writer.name("formatId").value(document.formatId)
        writer.name("schemaVersion").value(document.schemaVersion)
        writer.name("exportedAt").value(document.exportedAt.toString())
        writer.name("data")
        writeData(writer, document.data, document.schemaVersion)
        writer.endObject()
    }

    private fun writeData(writer: JsonWriter, data: BackupData, schemaVersion: Int) {
        writer.beginObject()
        writer.name("media").beginArray()
        data.media.forEach { writeMedia(writer, it) }
        writer.endArray()
        writer.name("seasons").beginArray()
        data.seasons.forEach { writeSeason(writer, it) }
        writer.endArray()
        writer.name("episodes").beginArray()
        data.episodes.forEach { writeEpisode(writer, it) }
        writer.endArray()
        writer.name("library").beginArray()
        data.library.forEach { writeLibrary(writer, it) }
        writer.endArray()
        writer.name("movieProgress").beginArray()
        data.movieProgress.forEach { writeMovieProgress(writer, it) }
        writer.endArray()
        writer.name("seriesProgress").beginArray()
        data.seriesProgress.forEach { writeSeriesProgress(writer, it) }
        writer.endArray()
        writer.name("abandonedSeries").beginArray()
        data.abandonedSeries.forEach { writeAbandonedSeries(writer, it) }
        writer.endArray()
        writer.name("episodeProgress").beginArray()
        data.episodeProgress.forEach { writeEpisodeProgress(writer, it) }
        writer.endArray()
        writer.name("ratings").beginArray()
        data.ratings.forEach { writeRating(writer, it) }
        writer.endArray()

        writer.name("preferences")
        writePreferences(writer, data.preferences, schemaVersion)
        writer.endObject()
    }

    private fun writeRef(writer: JsonWriter, ref: BackupRef) {
        writer.beginObject().name("source").value(ref.source.name).name("externalId").value(ref.externalId).endObject()
    }

    private fun writeNullable(writer: JsonWriter, name: String, value: String?) {
        writer.name(name)
        if (value == null) writer.nullValue() else writer.value(value)
    }

    private fun writeMedia(writer: JsonWriter, media: BackupMedia) {
        writer.beginObject()
        writer.name("primaryRef")
        writeRef(writer, media.primaryRef)
        writer.name("externalRefs").beginArray()
        media.externalRefs.forEach { writeRef(writer, it) }
        writer.endArray()
        writer.name("mediaType").value(media.mediaType.name)
        writer.name("title").value(media.title)
        writeNullable(writer, "originalTitle", media.originalTitle)
        writeNullable(writer, "overview", media.overview)
        writeNullable(writer, "posterUrl", media.posterUrl)
        writeNullable(writer, "releaseDate", media.releaseDate?.toString())
        writer.name("isFavorite").value(media.isFavorite)
        writeNullable(writer, "favoriteAddedAt", media.favoriteAddedAt?.toString())
        writer.name("runtimeMinutes").value(media.runtimeMinutes)
        writer.name("genres").beginArray()
        media.genres.forEach { genre ->
            writer.beginObject()
            writer.name("name").value(genre.name)
            writeNullable(writer, "source", genre.source?.name)
            writer.name("genreId").value(genre.genreId)
            writer.endObject()
        }
        writer.endArray()
        writer.endObject()
    }

    private fun writeSeason(writer: JsonWriter, season: BackupSeason) {
        writer.beginObject()
        writer.name("mediaRef")
        writeRef(writer, season.mediaRef)
        writer.name("externalRef")
        writeRef(writer, season.externalRef)
        writer.name("seasonNumber").value(season.seasonNumber)
        writeNullable(writer, "name", season.name)
        writeNullable(writer, "overview", season.overview)
        writeNullable(writer, "posterUrl", season.posterUrl)
        writeNullable(writer, "airDate", season.airDate?.toString())
        writer.name("episodeCount").value(season.episodeCount)
        writer.name("isKnownEmpty").value(season.isKnownEmpty)
        writer.endObject()
    }

    private fun writeEpisode(writer: JsonWriter, episode: BackupEpisode) {
        writer.beginObject()
        writer.name("seasonRef")
        writeRef(writer, episode.seasonRef)
        writer.name("externalRef")
        writeRef(writer, episode.externalRef)
        writer.name("episodeNumber").value(episode.episodeNumber)
        writer.name("title").value(episode.title)
        writeNullable(writer, "overview", episode.overview)
        writeNullable(writer, "airDate", episode.airDate?.toString())
        if (episode.runtimeMinutes == null) {
            writer.name("runtimeMinutes").nullValue()
        } else {
            writer.name("runtimeMinutes").value(episode.runtimeMinutes)
        }
        writeNullable(writer, "stillUrl", episode.stillUrl)
        writer.endObject()
    }

    private fun writeLibrary(writer: JsonWriter, entry: BackupLibraryEntry) {
        writer.beginObject().name("mediaRef")
        writeRef(writer, entry.mediaRef)
        writeNullable(writer, "mediaType", entry.mediaType?.name)
        writer.name("addedAt").value(entry.addedAt.toString()).endObject()
    }

    private fun writeMovieProgress(writer: JsonWriter, progress: BackupMovieProgress) {
        writer.beginObject()
        writer.name("mediaRef")
        writeRef(writer, progress.mediaRef)
        writer.name("watchedAt").value(progress.watchedAt.toString())
        writeNullable(writer, "watchedDate", progress.watchedDate?.toString())
        writer.endObject()
    }

    private fun writeSeriesProgress(writer: JsonWriter, progress: BackupSeriesProgress) {
        writer.beginObject()
        writer.name("mediaRef")
        writeRef(writer, progress.mediaRef)
        writer.name("completedAt").value(progress.completedAt.toString())
        writeNullable(writer, "watchedDate", progress.watchedDate?.toString())
        writer.endObject()
    }

    private fun writeAbandonedSeries(writer: JsonWriter, abandoned: BackupAbandonedSeries) {
        writer.beginObject()
        writer.name("mediaRef")
        writeRef(writer, abandoned.mediaRef)
        writer.endObject()
    }

    private fun writeEpisodeProgress(writer: JsonWriter, progress: BackupEpisodeProgress) {
        writer.beginObject().name("episodeRef")
        writeRef(writer, progress.episodeRef)
        writer.name("watchedAt").value(progress.watchedAt.toString()).endObject()
    }

    private fun writeRating(writer: JsonWriter, rating: BackupRating) {
        writer.beginObject().name("mediaRef")
        writeRef(writer, rating.mediaRef)
        writeNullable(writer, "mediaType", rating.mediaType?.name)
        writer.name("rating").value(rating.rating)
        writer.name("ratedAt").value(rating.ratedAt.toString())
        writer.name("updatedAt").value(rating.updatedAt.toString()).endObject()
    }

    private fun writePreferences(writer: JsonWriter, preferences: BackupPreferences, schemaVersion: Int) {
        writer.beginObject()
        writer.name("notificationLeadDays").value(preferences.notificationLeadDays)
        writer.name("notifyMovieReleases").value(preferences.notifyMovieReleases)
        writer.name("notifySeasonPremieres").value(preferences.notifySeasonPremieres)
        writer.name("notifyEpisodeAirings").value(preferences.notifyEpisodeAirings)
        if (schemaVersion >= 3) {
            writer.name("theme").value(preferences.theme.name)
            writer.name("language").value(preferences.language.name)
            writer.name("hideEpisodeSpoilers").value(preferences.hideEpisodeSpoilers)
            writer.name("profileDisplayModes").beginObject()
            writer.name("watchedMovies").value(preferences.profileDisplayModes.watchedMovies.name)
            writer.name("watchedTvSeries").value(preferences.profileDisplayModes.watchedTvSeries.name)
            writer.name("watchLaterMovies").value(preferences.profileDisplayModes.watchLaterMovies.name)
            writer.name("watchLaterTvSeries").value(preferences.profileDisplayModes.watchLaterTvSeries.name)
            writer.name("favoritesMovies").value(preferences.profileDisplayModes.favoritesMovies.name)
            writer.name("favoritesTvSeries").value(preferences.profileDisplayModes.favoritesTvSeries.name)
            writer.endObject()
        }
        writer.endObject()
    }

    private fun readDocument(reader: JsonReader): BackupParseResult {
        val token = try {
            reader.peek()
        } catch (_: EOFException) {
            problem(BackupFailureKind.INVALID_STRUCTURE)
        }
        if (token != JsonToken.BEGIN_OBJECT) problem(BackupFailureKind.INVALID_STRUCTURE)
        val header = JsonObject()
        var data: ((Int) -> BackupData)? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (val name = reader.nextName()) {
                "formatId" -> {
                    val value = readBoundedElement(reader, maxDepth = 4, maxNodes = 4)
                    header.add(name, value)
                    if (requiredString(header, "formatId") != BACKUP_FORMAT_ID) {
                        problem(BackupFailureKind.WRONG_FORMAT)
                    }
                }
                "schemaVersion" -> {
                    val value = readBoundedElement(reader, maxDepth = 4, maxNodes = 4)
                    header.add(name, value)
                    if (requiredInt(header, "schemaVersion") !in BACKUP_SCHEMA_VERSION_V1..BACKUP_SCHEMA_VERSION) {
                        problem(BackupFailureKind.UNSUPPORTED_VERSION)
                    }
                }
                "exportedAt" -> header.add(name, readBoundedElement(reader, maxDepth = 4, maxNodes = 4))
                "data" -> data = readData(reader)
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        if (reader.peek() != JsonToken.END_DOCUMENT) problem(BackupFailureKind.MALFORMED_JSON)

        val formatId = requiredString(header, "formatId")
        if (formatId != BACKUP_FORMAT_ID) problem(BackupFailureKind.WRONG_FORMAT)
        val schemaVersion = requiredInt(header, "schemaVersion")
        if (schemaVersion !in BACKUP_SCHEMA_VERSION_V1..BACKUP_SCHEMA_VERSION) {
            problem(BackupFailureKind.UNSUPPORTED_VERSION)
        }
        val exportedAt = requiredInstant(header, "exportedAt")
        val buildData = data ?: problem(BackupFailureKind.INVALID_STRUCTURE)
        return BackupParseResult.Success(BackupDocument(formatId, schemaVersion, exportedAt, buildData(schemaVersion)))
    }

    private fun readData(reader: JsonReader): (Int) -> BackupData {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return { problem(BackupFailureKind.INVALID_STRUCTURE) }
        }
        var media: Result<List<BackupMedia>>? = null
        var seasons: Result<List<BackupSeason>>? = null
        var episodes: Result<List<BackupEpisode>>? = null
        var library: Result<List<BackupLibraryEntry>>? = null
        var movieProgress: Result<List<BackupMovieProgress>>? = null
        var episodeProgress: Result<List<BackupEpisodeProgress>>? = null
        var ratings: Result<List<BackupRating>>? = null
        var preferences: JsonElement? = null
        var seriesProgress: Result<List<BackupSeriesProgress>>? = null
        var abandonedSeries: Result<List<BackupAbandonedSeries>>? = null
        var missingGenres = false
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "media" -> {
                    missingGenres = false
                    media = readRecords(reader, BackupLimits.MAX_MEDIA) { item ->
                        val obj = item.asObjectOrProblem()
                        if (!obj.has("genres")) missingGenres = true
                        readMedia(obj)
                    }
                }
                "seasons" -> seasons = readRecords(reader, BackupLimits.MAX_SEASONS, ::readSeason)
                "episodes" -> episodes = readRecords(reader, BackupLimits.MAX_EPISODES, ::readEpisode)
                "library" -> library = readRecords(reader, BackupLimits.MAX_MEDIA, ::readLibrary)
                "movieProgress" -> movieProgress = readRecords(reader, BackupLimits.MAX_MEDIA, ::readMovieProgress)
                "episodeProgress" -> {
                    episodeProgress = readRecords(reader, BackupLimits.MAX_EPISODES, ::readEpisodeProgress)
                }
                "ratings" -> ratings = readRecords(reader, BackupLimits.MAX_MEDIA, ::readRating)
                "preferences" -> preferences = readBoundedElement(reader, maxDepth = 16, maxNodes = 256)
                "seriesProgress" -> seriesProgress = readRecords(reader, BackupLimits.MAX_MEDIA, ::readSeriesProgress)
                "abandonedSeries" -> {
                    abandonedSeries = readRecords(reader, BackupLimits.MAX_MEDIA, ::readAbandonedSeries)
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()

        // The schema version may follow data. Only genres and preferences depend on it.
        return { version ->
            val titles = media.requiredRecords()
            if (version >= BACKUP_SCHEMA_VERSION_V2 && missingGenres) problem(BackupFailureKind.INVALID_STRUCTURE)
            BackupData(
                media = titles,
                seasons = seasons.requiredRecords(),
                episodes = episodes.requiredRecords(),
                library = library.requiredRecords(),
                movieProgress = movieProgress.requiredRecords(),
                episodeProgress = episodeProgress.requiredRecords(),
                ratings = ratings.requiredRecords(),
                preferences = readPreferences(
                    preferences?.asObjectOrProblem() ?: problem(BackupFailureKind.INVALID_STRUCTURE),
                    version
                ),
                seriesProgress = seriesProgress?.getOrThrow().orEmpty(),
                abandonedSeries = abandonedSeries?.getOrThrow().orEmpty()
            )
        }
    }

    private fun <T> readRecords(reader: JsonReader, maxCount: Int, parseItem: (JsonElement) -> T): Result<List<T>> {
        if (reader.peek() != JsonToken.BEGIN_ARRAY) {
            reader.skipValue()
            return Result.failure(BackupParseFailure(BackupFailureKind.INVALID_STRUCTURE))
        }
        val records = ArrayList<T>()
        var failure: Exception? = null
        var count = 0
        reader.beginArray()
        while (reader.hasNext()) {
            // Collection overflow takes precedence over an invalid record in that collection.
            if (count++ == maxCount) {
                failure = BackupParseFailure(BackupFailureKind.TOO_LARGE)
                records.clear()
            }
            if (failure != null) {
                reader.skipValue()
                continue
            }
            val item = readBoundedElement(
                reader,
                maxDepth = MAX_ELEMENT_DEPTH,
                maxNodes = MAX_RECORD_NODES
            )
            try {
                records.add(parseItem(item))
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (invalidRecord: Exception) {
                failure = invalidRecord
                records.clear()
            }
        }
        reader.endArray()
        return if (failure == null) Result.success(records) else Result.failure(failure)
    }

    private fun readBoundedElement(reader: JsonReader, maxDepth: Int, maxNodes: Int): JsonElement {
        var nodes = 0
        fun step(depth: Int): JsonElement {
            if (depth > maxDepth || ++nodes > maxNodes) problem(BackupFailureKind.TOO_LARGE)
            return when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    val obj = JsonObject()
                    while (reader.hasNext()) {
                        val name = reader.nextName()
                        if (name.length > BackupLimits.MAX_STRING) problem(BackupFailureKind.TOO_LARGE)
                        obj.add(name, step(depth + 1))
                    }
                    reader.endObject()
                    obj
                }
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    val array = JsonArray()
                    while (reader.hasNext()) array.add(step(depth + 1))
                    reader.endArray()
                    array
                }
                JsonToken.STRING -> JsonPrimitive(
                    reader.nextString().also {
                        if (it.length > BackupLimits.MAX_STRING) problem(BackupFailureKind.TOO_LARGE)
                    }
                )
                JsonToken.NUMBER -> {
                    val raw = reader.nextString()
                    if (raw.length > 64) problem(BackupFailureKind.TOO_LARGE)
                    JsonPrimitive(
                        try {
                            BigDecimal(raw)
                        } catch (_: NumberFormatException) {
                            problem(BackupFailureKind.INVALID_STRUCTURE)
                        }
                    )
                }
                JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
                JsonToken.NULL -> {
                    reader.nextNull()
                    JsonNull.INSTANCE
                }
                JsonToken.END_OBJECT, JsonToken.END_ARRAY, JsonToken.END_DOCUMENT, JsonToken.NAME ->
                    problem(BackupFailureKind.INVALID_STRUCTURE)
            }
        }
        return step(0)
    }

    private fun <T> Result<List<T>>?.requiredRecords(): List<T> =
        this?.getOrThrow() ?: problem(BackupFailureKind.INVALID_STRUCTURE)

    private fun readRef(value: JsonElement): BackupRef {
        val objectValue = value.asObjectOrProblem()
        val source = try {
            MediaSource.valueOf(requiredString(objectValue, "source"))
        } catch (
            _: Exception
        ) {
            problem(BackupFailureKind.INVALID_STRUCTURE)
        }
        val externalId = requiredString(objectValue, "externalId")
        return BackupRef(source, externalId)
    }

    private fun readMedia(objectValue: JsonObject): BackupMedia = BackupMedia(
        primaryRef = readRef(required(objectValue, "primaryRef")),
        externalRefs = requiredArray(objectValue, "externalRefs", BackupLimits.MAX_MEDIA).map(::readRef),
        mediaType = readMediaType(requiredString(objectValue, "mediaType")),
        title = requiredString(objectValue, "title"),
        originalTitle = nullableString(objectValue, "originalTitle"),
        overview = nullableString(objectValue, "overview"),
        posterUrl = nullableString(objectValue, "posterUrl"),
        releaseDate = nullableDate(objectValue, "releaseDate"),
        isFavorite = booleanOrDefault(objectValue, "isFavorite", false),
        favoriteAddedAt = nullableInstant(objectValue, "favoriteAddedAt"),
        runtimeMinutes = nullableInt(objectValue, "runtimeMinutes"),
        genres = readOptionalArray(objectValue, "genres", BackupLimits.MAX_GENRES_PER_MEDIA, ::readGenre)
    )

    private fun readGenre(value: JsonElement): BackupGenre {
        val obj = value.asObjectOrProblem()
        val source = nullableString(obj, "source")?.let { MediaSource.valueOf(it) }
        val id = obj.get("genreId")?.takeUnless { it.isJsonNull }?.let {
            if (!it.isJsonPrimitive || !it.asJsonPrimitive.isNumber) problem(BackupFailureKind.INVALID_STRUCTURE)
            BigDecimal(it.asString).longValueExact()
        }
        return BackupGenre(requiredString(obj, "name"), source, id)
    }

    private fun readSeason(value: JsonElement): BackupSeason {
        val objectValue = value.asObjectOrProblem()
        return BackupSeason(
            mediaRef = readRef(required(objectValue, "mediaRef")),
            externalRef = readRef(required(objectValue, "externalRef")),
            seasonNumber = requiredInt(objectValue, "seasonNumber"),
            name = nullableString(objectValue, "name"),
            overview = nullableString(objectValue, "overview"),
            posterUrl = nullableString(objectValue, "posterUrl"),
            airDate = nullableDate(objectValue, "airDate"),
            episodeCount = requiredInt(objectValue, "episodeCount"),
            isKnownEmpty = booleanOrDefault(objectValue, "isKnownEmpty", false)
        )
    }

    private fun readEpisode(value: JsonElement): BackupEpisode {
        val objectValue = value.asObjectOrProblem()
        return BackupEpisode(
            seasonRef = readRef(required(objectValue, "seasonRef")),
            externalRef = readRef(required(objectValue, "externalRef")),
            episodeNumber = requiredInt(objectValue, "episodeNumber"),
            title = requiredString(objectValue, "title"),
            overview = nullableString(objectValue, "overview"),
            airDate = nullableDate(objectValue, "airDate"),
            runtimeMinutes = nullableInt(objectValue, "runtimeMinutes"),
            stillUrl = nullableString(objectValue, "stillUrl")
        )
    }

    private fun readLibrary(value: JsonElement): BackupLibraryEntry {
        val objectValue = value.asObjectOrProblem()
        return BackupLibraryEntry(
            readRef(required(objectValue, "mediaRef")),
            requiredInstant(objectValue, "addedAt"),
            nullableString(objectValue, "mediaType")?.let(::readMediaType)
        )
    }

    private fun readMovieProgress(value: JsonElement): BackupMovieProgress {
        val objectValue = value.asObjectOrProblem()
        return BackupMovieProgress(
            mediaRef = readRef(required(objectValue, "mediaRef")),
            watchedAt = requiredInstant(objectValue, "watchedAt"),
            watchedDate = nullableDate(objectValue, "watchedDate")
        )
    }

    private fun readSeriesProgress(value: JsonElement): BackupSeriesProgress {
        val objectValue = value.asObjectOrProblem()
        return BackupSeriesProgress(
            mediaRef = readRef(required(objectValue, "mediaRef")),
            completedAt = requiredInstant(objectValue, "completedAt"),
            watchedDate = nullableDate(objectValue, "watchedDate")
        )
    }

    private fun readAbandonedSeries(value: JsonElement): BackupAbandonedSeries {
        val objectValue = value.asObjectOrProblem()
        return BackupAbandonedSeries(readRef(required(objectValue, "mediaRef")))
    }

    private fun readEpisodeProgress(value: JsonElement): BackupEpisodeProgress {
        val objectValue = value.asObjectOrProblem()
        return BackupEpisodeProgress(
            readRef(required(objectValue, "episodeRef")),
            requiredInstant(objectValue, "watchedAt")
        )
    }

    private fun readRating(value: JsonElement): BackupRating {
        val objectValue = value.asObjectOrProblem()
        return BackupRating(
            readRef(required(objectValue, "mediaRef")),
            requiredInt(objectValue, "rating"),
            requiredInstant(objectValue, "ratedAt"),
            requiredInstant(objectValue, "updatedAt"),
            nullableString(objectValue, "mediaType")?.let(::readMediaType)
        )
    }

    private fun readPreferences(value: JsonObject, schemaVersion: Int): BackupPreferences {
        val base = BackupPreferences(
            notificationLeadDays = requiredInt(value, "notificationLeadDays"),
            notifyMovieReleases = requiredBoolean(value, "notifyMovieReleases"),
            notifySeasonPremieres = requiredBoolean(value, "notifySeasonPremieres"),
            notifyEpisodeAirings = requiredBoolean(value, "notifyEpisodeAirings")
        )
        if (schemaVersion < 3) return base
        return base.copy(
            theme = readAppTheme(requiredString(value, "theme")),
            language = readAppLanguage(requiredString(value, "language")),
            hideEpisodeSpoilers = requiredBoolean(value, "hideEpisodeSpoilers"),
            profileDisplayModes = readProfileDisplayModes(
                required(value, "profileDisplayModes").asObjectOrProblem()
            )
        )
    }

    private fun readProfileDisplayModes(value: JsonObject) = ProfileDisplayModes(
        watchedMovies = readProfileViewMode(requiredString(value, "watchedMovies")),
        watchedTvSeries = readProfileViewMode(requiredString(value, "watchedTvSeries")),
        watchLaterMovies = readProfileViewMode(requiredString(value, "watchLaterMovies")),
        watchLaterTvSeries = readProfileViewMode(requiredString(value, "watchLaterTvSeries")),
        favoritesMovies = readProfileViewMode(requiredString(value, "favoritesMovies")),
        favoritesTvSeries = readProfileViewMode(requiredString(value, "favoritesTvSeries"))
    )

    private fun readAppTheme(value: String): AppTheme = try {
        AppTheme.valueOf(value)
    } catch (_: Exception) {
        problem(BackupFailureKind.INVALID_STRUCTURE)
    }

    private fun readAppLanguage(value: String): AppLanguage = try {
        AppLanguage.valueOf(value)
    } catch (_: Exception) {
        problem(BackupFailureKind.INVALID_STRUCTURE)
    }

    private fun readProfileViewMode(value: String): ProfileViewMode = try {
        ProfileViewMode.valueOf(value)
    } catch (_: Exception) {
        problem(BackupFailureKind.INVALID_STRUCTURE)
    }

    private fun readMediaType(value: String): MediaType = try {
        MediaType.valueOf(value)
    } catch (_: Exception) {
        problem(BackupFailureKind.INVALID_STRUCTURE)
    }

    private fun <T> readOptionalArray(
        obj: JsonObject,
        key: String,
        maxCount: Int,
        parseItem: (JsonElement) -> T
    ): List<T> {
        val elem = obj.get(key)
        if (elem == null) return emptyList()
        if (!elem.isJsonArray) problem(BackupFailureKind.INVALID_STRUCTURE)
        val array = elem.asJsonArray
        if (array.size() > maxCount) problem(BackupFailureKind.TOO_LARGE)
        return array.map(parseItem)
    }

    private fun requiredArray(obj: JsonObject, key: String, maxCount: Int): JsonArray {
        val elem = required(obj, key)
        if (!elem.isJsonArray) problem(BackupFailureKind.INVALID_STRUCTURE)
        val array = elem.asJsonArray
        if (array.size() > maxCount) problem(BackupFailureKind.TOO_LARGE)
        return array
    }

    private fun required(obj: JsonObject, key: String): JsonElement {
        val value = obj.get(key)
        if (value == null || value.isJsonNull) problem(BackupFailureKind.INVALID_STRUCTURE)
        return value
    }

    private fun requiredString(obj: JsonObject, key: String): String {
        val elem = required(obj, key)
        if (!elem.isJsonPrimitive || !elem.asJsonPrimitive.isString) problem(BackupFailureKind.INVALID_STRUCTURE)
        val value = elem.asString
        if (value.length > BackupLimits.MAX_STRING) problem(BackupFailureKind.TOO_LARGE)
        return value
    }

    private fun requiredInt(obj: JsonObject, key: String): Int = required(obj, key).exactIntOrProblem()

    private fun requiredBoolean(obj: JsonObject, key: String): Boolean {
        val elem = required(obj, key)
        if (!elem.isJsonPrimitive || !elem.asJsonPrimitive.isBoolean) problem(BackupFailureKind.INVALID_STRUCTURE)
        return elem.asBoolean
    }

    private fun booleanOrDefault(obj: JsonObject, key: String, default: Boolean): Boolean {
        val elem = obj.get(key)
        if (elem == null) return default
        if (!elem.isJsonPrimitive || !elem.asJsonPrimitive.isBoolean) problem(BackupFailureKind.INVALID_STRUCTURE)
        return elem.asBoolean
    }

    private fun requiredInstant(obj: JsonObject, key: String): Instant = try {
        Instant.parse(requiredString(obj, key))
    } catch (_: Exception) {
        problem(BackupFailureKind.INVALID_STRUCTURE)
    }

    private fun nullableString(obj: JsonObject, key: String): String? {
        val elem = obj.get(key)
        if (elem == null || elem.isJsonNull) return null
        if (!elem.isJsonPrimitive || !elem.asJsonPrimitive.isString) problem(BackupFailureKind.INVALID_STRUCTURE)
        val value = elem.asString
        if (value.length > BackupLimits.MAX_STRING) problem(BackupFailureKind.TOO_LARGE)
        return value
    }

    private fun nullableInt(obj: JsonObject, key: String): Int? {
        val elem = obj.get(key)
        if (elem == null || elem.isJsonNull) return null
        return elem.exactIntOrProblem()
    }

    private fun nullableDate(obj: JsonObject, key: String): LocalDate? = nullableString(obj, key)?.let { raw ->
        try {
            LocalDate.parse(raw)
        } catch (_: Exception) {
            problem(BackupFailureKind.INVALID_STRUCTURE)
        }
    }

    private fun nullableInstant(obj: JsonObject, key: String): Instant? = nullableString(obj, key)?.let { raw ->
        try {
            Instant.parse(raw)
        } catch (_: Exception) {
            problem(BackupFailureKind.INVALID_STRUCTURE)
        }
    }

    private fun JsonElement.asObjectOrProblem(): JsonObject {
        if (!isJsonObject) problem(BackupFailureKind.INVALID_STRUCTURE)
        return asJsonObject
    }

    private fun JsonElement.exactIntOrProblem(): Int {
        if (!isJsonPrimitive || !asJsonPrimitive.isNumber) problem(BackupFailureKind.INVALID_STRUCTURE)
        return try {
            BigDecimal(asString).intValueExact()
        } catch (_: ArithmeticException) {
            problem(BackupFailureKind.INVALID_STRUCTURE)
        } catch (_: NumberFormatException) {
            problem(BackupFailureKind.INVALID_STRUCTURE)
        }
    }

    private const val MAX_ELEMENT_DEPTH = 32
    private const val MAX_RECORD_NODES = 250_000

    private fun problem(kind: BackupFailureKind): Nothing = throw BackupParseFailure(kind)
}
