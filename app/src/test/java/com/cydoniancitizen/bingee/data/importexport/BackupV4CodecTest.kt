package com.cydoniancitizen.bingee.data.importexport

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupV4CodecTest {
    private val today = LocalDate.of(2026, 8, 18)
    private val now = Instant.parse("2026-08-18T12:00:00Z")
    private val exportedAt = Instant.parse("2026-08-04T10:00:00.123456789Z")

    @Test
    fun roundTripsCompletePersonalDataAndOmitsAbsentOrDefaultFields() {
        val original = richDocument()
        val encoded = encodeBytes(original)
        val jsonText = encoded.toString(Charsets.UTF_8)

        assertFalse("v4 export must be compact without formatting newlines", jsonText.contains('\n'))
        assertFalse(jsonText.contains("tmdbAliases"))
        assertFalse(jsonText.contains("localMediaId"))
        assertFalse(jsonText.contains("local_media_id"))
        assertFalse(jsonText.contains("posterUrl"))
        assertFalse(jsonText.contains("overview"))
        assertFalse(jsonText.contains("preferences"))
        assertFalse(jsonText.contains("\"favorite\":false"))
        assertFalse(jsonText.contains("\"abandoned\":false"))
        assertFalse(jsonText.contains("\"watchedEpisodes\":[]"))
        assertFalse(jsonText.contains(":null"))

        // Series 101 has updatedAt == ratedAt, so updatedAt must be omitted.
        val root = JsonParser.parseString(jsonText).asJsonObject
        val series0 = root.getAsJsonArray("series")[0].asJsonObject
        assertFalse(series0.getAsJsonObject("rating").has("updatedAt"))
        // Movie 1399 has updatedAt > ratedAt, so updatedAt must be present.
        val movie0 = root.getAsJsonArray("movies")[0].asJsonObject
        assertTrue(movie0.getAsJsonObject("rating").has("updatedAt"))
        // Series 303 has no watched episodes, so watchedEpisodes must be omitted.
        val series2 = root.getAsJsonArray("series")[2].asJsonObject
        assertFalse(series2.has("watchedEpisodes"))

        // Validate against JSON Schema v4.
        val schema = JsonParser.parseString(resource("backup/bingee-backup-v4.schema.json").toString(Charsets.UTF_8))
        val schemaErrors = validateV4Schema(schema, root, schema.asJsonObject, "$")
        assertTrue(schemaErrors.joinToString("\n"), schemaErrors.isEmpty())

        val collector = CollectingVisitor()
        val decoded = BackupV4JsonDecoder.decode(
            bytes = encoded,
            today = today,
            now = now,
            currentLibraryCount = 12,
            visitor = collector
        ) as BackupV4DecodeResult.Success

        assertEquals(original.movies, collector.movies)
        assertEquals(original.series, collector.series)
        assertEquals(4, decoded.preview.schemaVersion)
        assertEquals(exportedAt, decoded.preview.exportedAt)
        assertEquals(2, decoded.preview.movieCount)
        assertEquals(3, decoded.preview.seriesCount)
        assertEquals(5, decoded.preview.mediaCount)
        assertEquals(3, decoded.preview.libraryCount)
        assertEquals(3, decoded.preview.favoriteCount)
        assertEquals(1, decoded.preview.watchedMovieCount)
        assertEquals(1, decoded.preview.completedSeriesCount)
        assertEquals(1, decoded.preview.abandonedSeriesCount)
        assertEquals(3, decoded.preview.watchedEpisodeCount)
        assertEquals(3, decoded.preview.ratingCount)
        assertEquals(12, decoded.preview.currentLibraryCount)
    }

    @Test
    fun sameTmdbIdAllowedAcrossMoviesAndSeriesWithIndependentPersonalData() {
        val doc = BackupV4Document(
            exportedAt = exportedAt,
            movies = listOf(
                BackupV4Movie(
                    tmdbId = 1399L,
                    title = "Movie 1399",
                    watchedAt = Instant.parse("2026-07-01T10:00:00Z")
                )
            ),
            series = listOf(
                BackupV4Series(
                    header = BackupV4SeriesHeader(
                        tmdbId = 1399L,
                        title = "Series 1399",
                        addedAt = Instant.parse("2026-07-02T10:00:00Z"),
                        abandoned = true
                    )
                )
            )
        )
        val collector = CollectingVisitor()
        val result = BackupV4JsonDecoder.decode(encodeBytes(doc), today, now, visitor = collector)
        assertTrue(result is BackupV4DecodeResult.Success)
        assertEquals(1, collector.movies.size)
        assertEquals(1, collector.series.size)
        assertEquals(1399L, collector.movies.single().tmdbId)
        assertEquals(1399L, collector.series.single().header.tmdbId)
    }

    @Test
    fun preservesOutOfLibraryPersonalDataLegacyFavoritesSpecialsAndNanosecondPrecision() {
        val nanoInstant = Instant.parse("2026-06-15T23:59:59.987654321Z")
        val doc = BackupV4Document(
            exportedAt = nanoInstant,
            movies = listOf(
                BackupV4Movie(
                    tmdbId = 701L,
                    title = "Legacy Favorite Without Timestamp",
                    favorite = true,
                    favoriteAddedAt = null
                ),
                BackupV4Movie(
                    tmdbId = 702L,
                    title = "Rated Only Outside Library",
                    rating = BackupV4Rating(10, nanoInstant, nanoInstant)
                )
            ),
            series = listOf(
                BackupV4Series(
                    header = BackupV4SeriesHeader(
                        tmdbId = 801L,
                        title = "Specials Only Outside Library"
                    ),
                    watchedEpisodes = listOf(
                        BackupV4WatchedEpisode(9001L, season = 0, episode = 1, watchedAt = nanoInstant)
                    )
                )
            )
        )
        val collector = CollectingVisitor()
        val result = BackupV4JsonDecoder.decode(encodeBytes(doc), today, now, visitor = collector)
        assertTrue(result is BackupV4DecodeResult.Success)
        assertTrue(collector.movies[0].favorite)
        assertNull(collector.movies[0].favoriteAddedAt)
        assertNull(collector.movies[0].addedAt)
        assertEquals(nanoInstant, collector.movies[1].rating?.ratedAt)
        assertEquals(nanoInstant, collector.movies[1].rating?.updatedAt)
        assertEquals(0, collector.series.single().watchedEpisodes.single().season)
        assertEquals(nanoInstant, collector.series.single().watchedEpisodes.single().watchedAt)
    }

    @Test
    fun acceptsVariableFractionalSecondDigitsZeroThroughNineAndRejectsInvalidTimestamps() {
        for (timestamp in listOf(
            "2026-08-04T10:00:00Z",
            "2026-08-04T10:00:00.5Z",
            "2026-08-04T10:00:00.12Z",
            "2026-08-04T10:00:00.123Z",
            "2026-08-04T10:00:00.123456Z",
            "2026-08-04T10:00:00.123456789Z",
            "0001-01-01T00:00:00Z",
            "2024-02-29T12:00:00Z"
        )) {
            val json =
                """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"$timestamp","movies":[],"series":[]}"""
            val decoded = BackupV4JsonDecoder.decode(json.toByteArray(), today, now)
            assertTrue("Expected valid timestamp: $timestamp", decoded is BackupV4DecodeResult.Success)
        }

        for (invalid in listOf(
            "2026-08-04T10:00:00+00:00",
            "2026-08-04T10:00:00+02:00",
            "2026-08-04T10:00:00z",
            "2026-08-04T10:00:00.Z",
            "2026-08-04T10:00:00.1234567890Z",
            "2026-02-29T10:00:00Z",
            "0000-01-01T00:00:00Z",
            "2026-08-04 10:00:00Z",
            "2026-08-04T24:00:00Z",
            "2026-08-04T10:00:60Z"
        )) {
            val json =
                """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"$invalid","movies":[],"series":[]}"""
            val decoded = BackupV4JsonDecoder.decode(json.toByteArray(), today, now) as BackupV4DecodeResult.Failure
            assertEquals("Expected VALIDATION for $invalid", BackupFailureKind.VALIDATION, decoded.failure.kind)
        }
    }

    @Test
    fun aliasesAndCivilDatesSurviveClockRollbackForBothMediaTypes() {
        val original = richDocument()
        val date = LocalDate.of(2028, 2, 29)
        val instant = Instant.parse("2028-02-29T12:34:56.123456789Z")
        val movie = original.movies.first().copy(
            tmdbAliases = listOf(42L, 99L),
            watchedDate = date,
            watchedAt = instant
        )
        val series = original.series.first()
        val header = series.header.copy(tmdbAliases = listOf(42L), watchedDate = date, completedAt = instant)
        val document = original.copy(movies = listOf(movie), series = listOf(series.copy(header = header)))
        val bytes = encodeBytes(document)
        val visitor = CollectingVisitor()
        val result = BackupV4JsonDecoder.decode(bytes, LocalDate.of(2000, 1, 1), Instant.EPOCH, visitor = visitor)
        assertTrue(result is BackupV4DecodeResult.Success)
        assertEquals(document.movies, visitor.movies)
        assertEquals(document.series, visitor.series)
        val invalid = bytes.toString(Charsets.UTF_8).replace("2028-02-29", "2027-02-29")
        assertTrue(BackupV4JsonDecoder.decode(invalid.toByteArray(), today, now) is BackupV4DecodeResult.Failure)
    }

    @Test
    fun aliasLimitIsDocumentWideAndSymmetric() {
        val aliases = List(BackupV4Limits.MAX_ALIASES) { it.toLong() + 2 }
        val movie = BackupV4Movie(1, "Movie", favorite = true, tmdbAliases = aliases)
        val series = BackupV4Series(BackupV4SeriesHeader(1, "Series", favorite = true))
        val document = richDocument().copy(movies = listOf(movie), series = listOf(series))
        val bytes = encodeBytes(document)
        assertTrue(BackupV4JsonDecoder.decode(bytes, today, now) is BackupV4DecodeResult.Success)
        val overflow = document.copy(
            series = listOf(series.copy(header = series.header.copy(tmdbAliases = listOf(2L))))
        )
        val failure = runCatching { encodeBytes(overflow) }.exceptionOrNull()
        assertEquals(BackupFailureKind.EXPORT_TOO_LARGE, (failure as BackupExportFailure).kind)
        val invalid = bytes.toString(
            Charsets.UTF_8
        ).replace(""" "Series" """.trim(), """ "Series","tmdbAliases":[2] """.trim())
        val decoded = BackupV4JsonDecoder.decode(invalid.toByteArray(), today, now) as BackupV4DecodeResult.Failure
        assertEquals(BackupFailureKind.TOO_LARGE, decoded.failure.kind)
    }

    @Test
    fun rejectsAliasCollisionsInEitherOrderAndAcrossSeries() {
        val bytes = resource("backup/v4/valid-aliases.json")
        val text = bytes.toString(Charsets.UTF_8)
        val visitor = CollectingVisitor()
        assertTrue(BackupV4JsonDecoder.decode(bytes, today, now, visitor = visitor) is BackupV4DecodeResult.Success)
        assertTrue(visitor.movies.first().tmdbAliases.isEmpty())
        assertEquals(listOf(42L, 99L), visitor.movies.last().tmdbAliases)
        for (replacement in listOf("[550]", "[42]", "[null]", "[0]", "[9007199254740992]")) {
            val invalid = text.replace("[]", replacement).toByteArray()
            assertTrue(replacement, BackupV4JsonDecoder.decode(invalid, today, now) is BackupV4DecodeResult.Failure)
        }
        val series = visitor.series.single()
        val other = series.copy(header = series.header.copy(tmdbId = 50L))
        val conflict = richDocument().copy(series = listOf(series, other))
        val failure = runCatching { encodeBytes(conflict) }.exceptionOrNull()
        assertEquals(BackupFailureKind.CONFLICTING_REFERENCE, (failure as BackupExportFailure).kind)
    }

    @Test
    fun preservesPersonalDatesRegardlessOfClockEvenWhenMoviesAppearBeforeExportedAt() {
        val transferInstant = Instant.parse("2026-11-28T10:00:00Z")
        val watchedDate = LocalDate.of(2026, 11, 29)
        val honoluluDay = transferInstant.atZone(ZoneId.of("Pacific/Honolulu")).toLocalDate()
        assertEquals(LocalDate.of(2026, 11, 28), honoluluDay)

        val reorderedValid =
            """{"movies":[{"tmdbId":550,"title":"Movie","watchedAt":"2026-11-28T09:00:00Z","watchedDate":"2026-11-29"}],"series":[],"exportedAt":"2026-11-28T10:00:00Z","schemaVersion":4,"formatId":"bingee-backup"}"""
        assertTrue(
            BackupV4JsonDecoder.decode(reorderedValid.toByteArray(), honoluluDay, transferInstant)
                is BackupV4DecodeResult.Success
        )

        val oneNanoTooEarly =
            """{"movies":[{"tmdbId":550,"title":"Movie","watchedAt":"2026-11-28T09:00:00Z","watchedDate":"2026-11-29"}],"series":[],"exportedAt":"2026-11-28T09:59:59.999999999Z","schemaVersion":4,"formatId":"bingee-backup"}"""
        for (day in listOf(honoluluDay.minusYears(10), honoluluDay.plusYears(10))) {
            val visitor = CollectingVisitor()
            val result = BackupV4JsonDecoder.decode(
                oneNanoTooEarly.toByteArray(),
                day,
                day.atStartOfDay(java.time.ZoneOffset.UTC).toInstant(),
                visitor = visitor
            )
            assertTrue(result is BackupV4DecodeResult.Success)
            assertEquals(watchedDate, visitor.movies.single().watchedDate)
        }
    }

    @Test
    fun preservesUnicodeAcrossBufferBoundariesAndRejectsInvalidUtf8() {
        val longUnicodeTitle = "日本語🎬العربية—\"quoted\"\tline\n" + "é".repeat(4_000)
        val doc = BackupV4Document(
            exportedAt = exportedAt,
            movies = listOf(BackupV4Movie(tmdbId = 1L, title = longUnicodeTitle, favorite = true)),
            series = emptyList()
        )
        val encoded = encodeBytes(doc)
        val collector = CollectingVisitor()
        val parsed = BackupV4JsonDecoder.decode(encoded, today, now, visitor = collector)
        assertTrue(parsed is BackupV4DecodeResult.Success)
        assertEquals(longUnicodeTitle, collector.movies.single().title)

        val invalidStart = byteArrayOf(0xC3.toByte(), 0x28)
        assertEquals(
            BackupFailureKind.INVALID_UTF8,
            (BackupV4JsonDecoder.decode(invalidStart, today, now) as BackupV4DecodeResult.Failure).failure.kind
        )
        val trailingInvalid = encoded + byteArrayOf(0xC3.toByte())
        assertEquals(
            BackupFailureKind.INVALID_UTF8,
            (BackupV4JsonDecoder.decode(trailingInvalid, today, now) as BackupV4DecodeResult.Failure).failure.kind
        )
    }

    @Test
    fun acceptsOptionalDefaultsAndUnknownFieldsAndRejectsExplicitNulls() {
        val withExplicitDefaultsAndUnknowns =
            """{
                "formatId":"bingee-backup",
                "schemaVersion":4,
                "exportedAt":"2026-08-04T10:00:00Z",
                "futureRoot":{"nested":[1,true,null,"ok"]},
                "movies":[
                    {"tmdbId":1,"title":"M","favorite":false,"addedAt":"2026-01-01T00:00:00Z","extraMovie":123}
                ],
                "series":[
                    {"tmdbId":2,"title":"S","favorite":false,"abandoned":false,"addedAt":"2026-01-01T00:00:00Z","watchedEpisodes":[],"extraSeries":true}
                ]
            }"""
        val collector = CollectingVisitor()
        val ok = BackupV4JsonDecoder.decode(
            withExplicitDefaultsAndUnknowns.toByteArray(),
            today,
            now,
            visitor = collector
        )
        assertTrue(ok is BackupV4DecodeResult.Success)
        assertFalse(collector.movies.single().favorite)
        assertTrue(collector.series.single().watchedEpisodes.isEmpty())

        val withExplicitNull =
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[{"tmdbId":1,"title":"M","year":null,"favorite":true}],"series":[]}"""
        val failed = BackupV4JsonDecoder.decode(
            withExplicitNull.toByteArray(),
            today,
            now
        ) as BackupV4DecodeResult.Failure
        assertEquals(BackupFailureKind.INVALID_STRUCTURE, failed.failure.kind)
    }

    @Test
    fun rejectsMalformedStrictJsonAndNonIntegerNumbers() {
        for (malformed in listOf(
            "{",
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[],"series":[]} {}""",
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[,],"series":[]}""",
            """/* comment */{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[],"series":[]}""",
            """{formatId:"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[],"series":[]}"""
        )) {
            val res = BackupV4JsonDecoder.decode(malformed.toByteArray(), today, now) as BackupV4DecodeResult.Failure
            assertEquals("Expected MALFORMED_JSON for $malformed", BackupFailureKind.MALFORMED_JSON, res.failure.kind)
        }

        for (badNumber in listOf("1.5", "1.0", "1e2", "\"10\"", "-0")) {
            val json =
                """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[{"tmdbId":$badNumber,"title":"M","favorite":true}],"series":[]}"""
            val res = BackupV4JsonDecoder.decode(json.toByteArray(), today, now) as BackupV4DecodeResult.Failure
            assertEquals(
                "Expected INVALID_STRUCTURE for tmdbId=$badNumber",
                BackupFailureKind.INVALID_STRUCTURE,
                res.failure.kind
            )
        }

        val negZeroSeason =
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[],"series":[{"tmdbId":2,"title":"S","watchedEpisodes":[{"tmdbId":10,"season":-0,"episode":1,"watchedAt":"2026-01-01T00:00:00Z"}]}]}"""
        assertEquals(
            BackupFailureKind.INVALID_STRUCTURE,
            (
                BackupV4JsonDecoder.decode(
                    negZeroSeason.toByteArray(),
                    today,
                    now
                ) as BackupV4DecodeResult.Failure
                ).failure.kind
        )
    }

    @Test
    fun rejectsDuplicatePropertiesAtEveryObjectLevelIncludingUnknownObjects() {
        val cases = listOf(
            // Duplicate root known key
            """{"formatId":"bingee-backup","formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[],"series":[]}""",
            // Duplicate root unknown key
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[],"series":[],"x":1,"x":2}""",
            // Duplicate key inside nested unknown object
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[],"series":[],"x":{"a":1,"a":2}}""",
            // Duplicate movie key
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[{"tmdbId":1,"title":"A","title":"B","favorite":true}],"series":[]}""",
            // Duplicate rating key
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[{"tmdbId":1,"title":"A","rating":{"value":8,"value":9,"ratedAt":"2026-01-01T00:00:00Z"}}],"series":[]}""",
            // Duplicate series key
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[],"series":[{"tmdbId":2,"title":"S","abandoned":true,"abandoned":false,"addedAt":"2026-01-01T00:00:00Z"}]}""",
            // Duplicate episode key
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[],"series":[{"tmdbId":2,"title":"S","watchedEpisodes":[{"tmdbId":10,"season":1,"episode":1,"episode":2,"watchedAt":"2026-01-01T00:00:00Z"}]}]}"""
        )
        for (json in cases) {
            val res = BackupV4JsonDecoder.decode(json.toByteArray(), today, now) as BackupV4DecodeResult.Failure
            assertEquals(
                "Expected INVALID_STRUCTURE for duplicate property in $json",
                BackupFailureKind.INVALID_STRUCTURE,
                res.failure.kind
            )
        }
    }

    @Test
    fun distinguishesDuplicateIdentityFromConflictingReferencesForEpisodes() {
        // Exact duplicate episode in same series -> DUPLICATE_IDENTITY
        val exactDup =
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[],"series":[{"tmdbId":2,"title":"S","watchedEpisodes":[{"tmdbId":10,"season":1,"episode":1,"watchedAt":"2026-01-01T00:00:00Z"},{"tmdbId":10,"season":1,"episode":1,"watchedAt":"2026-01-02T00:00:00Z"}]}]}"""
        assertEquals(
            BackupFailureKind.DUPLICATE_IDENTITY,
            (
                BackupV4JsonDecoder.decode(
                    exactDup.toByteArray(),
                    today,
                    now
                ) as BackupV4DecodeResult.Failure
                ).failure.kind
        )

        // Same episode tmdbId with different (season, episode) -> CONFLICTING_REFERENCE
        val sameIdDifferentCoord =
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[],"series":[{"tmdbId":2,"title":"S","watchedEpisodes":[{"tmdbId":10,"season":1,"episode":1,"watchedAt":"2026-01-01T00:00:00Z"},{"tmdbId":10,"season":1,"episode":2,"watchedAt":"2026-01-02T00:00:00Z"}]}]}"""
        assertEquals(
            BackupFailureKind.CONFLICTING_REFERENCE,
            (
                BackupV4JsonDecoder.decode(
                    sameIdDifferentCoord.toByteArray(),
                    today,
                    now
                ) as BackupV4DecodeResult.Failure
                ).failure.kind
        )

        // Different episode tmdbId with same (season, episode) -> CONFLICTING_REFERENCE
        val differentIdSameCoord =
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[],"series":[{"tmdbId":2,"title":"S","watchedEpisodes":[{"tmdbId":10,"season":1,"episode":1,"watchedAt":"2026-01-01T00:00:00Z"},{"tmdbId":11,"season":1,"episode":1,"watchedAt":"2026-01-02T00:00:00Z"}]}]}"""
        assertEquals(
            BackupFailureKind.CONFLICTING_REFERENCE,
            (
                BackupV4JsonDecoder.decode(
                    differentIdSameCoord.toByteArray(),
                    today,
                    now
                ) as BackupV4DecodeResult.Failure
                ).failure.kind
        )

        // Same episode tmdbId across two different series -> CONFLICTING_REFERENCE
        val crossSeries =
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[],"series":[{"tmdbId":2,"title":"S1","watchedEpisodes":[{"tmdbId":10,"season":1,"episode":1,"watchedAt":"2026-01-01T00:00:00Z"}]},{"tmdbId":3,"title":"S2","watchedEpisodes":[{"tmdbId":10,"season":1,"episode":1,"watchedAt":"2026-01-01T00:00:00Z"}]}]}"""
        assertEquals(
            BackupFailureKind.CONFLICTING_REFERENCE,
            (
                BackupV4JsonDecoder.decode(
                    crossSeries.toByteArray(),
                    today,
                    now
                ) as BackupV4DecodeResult.Failure
                ).failure.kind
        )
    }

    @Test
    fun enforcesStreamByteBoundaryUnknownNestingAndSymmetricExportLimits() {
        val doc = richDocument()
        val encoded = encodeBytes(doc)
        val input = object : ByteArrayInputStream(encoded + ByteArray(64) { ' '.code.toByte() }) {
            override fun close() = error("Caller owns the stream")
        }
        assertTrue(
            BackupV4JsonDecoder.decode(encoded.inputStream(), today, now, maxBytes = encoded.size.toLong())
                is BackupV4DecodeResult.Success
        )
        val overflow = BackupV4JsonDecoder.decode(
            input,
            today,
            now,
            maxBytes = encoded.size.toLong()
        ) as BackupV4DecodeResult.Failure
        assertEquals(BackupFailureKind.TOO_LARGE, overflow.failure.kind)
        assertEquals(63, input.available())

        val deepUnknown = "[".repeat(40) + "]".repeat(40)
        val nestedJson =
            """{"formatId":"bingee-backup","schemaVersion":4,"exportedAt":"2026-08-04T10:00:00Z","movies":[],"series":[],"extra":$deepUnknown}"""
        assertEquals(
            BackupFailureKind.TOO_LARGE,
            (
                BackupV4JsonDecoder.decode(
                    nestedJson.toByteArray(),
                    today,
                    now
                ) as BackupV4DecodeResult.Failure
                ).failure.kind
        )

        // Writer enforces exact same byte ceiling.
        var failed = false
        try {
            BackupV4JsonWriter.writeDocument(ByteArrayOutputStream(), doc, maxBytes = encoded.size.toLong() - 1L)
        } catch (ex: BackupExportFailure) {
            failed = ex.kind == BackupFailureKind.EXPORT_TOO_LARGE
        }
        assertTrue("Writer must fail with EXPORT_TOO_LARGE when exceeding maxBytes", failed)
    }

    @Test
    fun validatesAllCommittedV4FixturesAndMatchesDocsParity() {
        val schema = JsonParser.parseString(resource("backup/bingee-backup-v4.schema.json").toString(Charsets.UTF_8))

        // Valid fixtures must pass both schema and streaming decoder.
        for (name in listOf("valid-minimal.json", "valid-full.json", "valid-aliases.json")) {
            val bytes = resource("backup/v4/$name")
            val json = JsonParser.parseString(bytes.toString(Charsets.UTF_8))
            val errors = validateV4Schema(schema, json, schema.asJsonObject, "$")
            assertTrue("$name schema errors: $errors", errors.isEmpty())
            val decoded = BackupV4JsonDecoder.decode(bytes, today, now)
            assertTrue("$name should decode", decoded is BackupV4DecodeResult.Success)
        }

        val expectedInvalid = mapOf(
            "invalid-alias-null.json" to BackupFailureKind.INVALID_STRUCTURE,
            "invalid-alias-duplicate.json" to BackupFailureKind.CONFLICTING_REFERENCE,
            "invalid-alias-primary.json" to BackupFailureKind.CONFLICTING_REFERENCE,
            "invalid-alias-conflict.json" to BackupFailureKind.CONFLICTING_REFERENCE,
            "invalid-malformed.json" to BackupFailureKind.MALFORMED_JSON,
            "invalid-wrong-format.json" to BackupFailureKind.WRONG_FORMAT,
            "invalid-unsupported-version.json" to BackupFailureKind.UNSUPPORTED_VERSION,
            "invalid-duplicate-property.json" to BackupFailureKind.INVALID_STRUCTURE,
            "invalid-duplicate-movie-id.json" to BackupFailureKind.DUPLICATE_IDENTITY,
            "invalid-duplicate-series-id.json" to BackupFailureKind.DUPLICATE_IDENTITY,
            "invalid-conflicting-episode-id-cross-series.json" to BackupFailureKind.CONFLICTING_REFERENCE,
            "invalid-conflicting-episode-coordinates.json" to BackupFailureKind.CONFLICTING_REFERENCE,
            "invalid-no-personal-data.json" to BackupFailureKind.VALIDATION,
            "invalid-abandoned-outside-library.json" to BackupFailureKind.VALIDATION,
            "invalid-favorite-timestamp-without-flag.json" to BackupFailureKind.VALIDATION,
            "invalid-watched-date-without-watched-at.json" to BackupFailureKind.VALIDATION,
            "invalid-rating-range.json" to BackupFailureKind.VALIDATION,
            "invalid-rating-timestamp-order.json" to BackupFailureKind.VALIDATION,
            "invalid-timestamp.json" to BackupFailureKind.VALIDATION,
            "invalid-tmdb-id-overflow.json" to BackupFailureKind.VALIDATION
        )
        for ((name, expectedKind) in expectedInvalid) {
            val bytes = resource("backup/v4/$name")
            val decoded = BackupV4JsonDecoder.decode(bytes, today, now)
            assertTrue("$name must fail", decoded is BackupV4DecodeResult.Failure)
            assertEquals(name, expectedKind, (decoded as BackupV4DecodeResult.Failure).failure.kind)
        }

        // Verify docs/ copies stay byte-identical to test resources when running from repo tree.
        val docsSchema = File("../docs/backup/bingee-backup-v4.schema.json")
        if (docsSchema.isFile) {
            assertEquals(
                docsSchema.readText(Charsets.UTF_8),
                resource("backup/bingee-backup-v4.schema.json").toString(Charsets.UTF_8)
            )
            for (name in listOf("valid-minimal.json", "valid-full.json", "valid-aliases.json") + expectedInvalid.keys) {
                val docFixture = File("../docs/backup/fixtures/v4/$name")
                assertTrue("Missing docs fixture $name", docFixture.isFile)
                assertEquals(docFixture.readText(Charsets.UTF_8), resource("backup/v4/$name").toString(Charsets.UTF_8))
            }
        }
    }

    @Test
    fun inspectorDispatchesLegacyV1ThroughV3AndV4WithoutRegressions() {
        // Legacy v1 fixture
        val v1Result = BackupArchiveInspector.inspect(
            resource("backup/valid-full.json").inputStream(),
            today,
            now,
            currentLibraryCount = 4
        )
        assertTrue(v1Result is BackupInspectResult.Legacy)
        val v1 = v1Result as BackupInspectResult.Legacy
        assertEquals(1, v1.preview.schemaVersion)
        assertEquals(4, v1.preview.currentLibraryCount)

        // Legacy v2 and v3 encoded by BackupJsonCodec
        val v1Doc = (BackupJsonCodec.parse(resource("backup/valid-full.json")) as BackupParseResult.Success).document
        for (version in listOf(BACKUP_SCHEMA_VERSION_V2, BACKUP_SCHEMA_VERSION)) {
            val encoded = BackupJsonCodec.encode(v1Doc.copy(schemaVersion = version))
            val inspected = BackupArchiveInspector.inspect(encoded.inputStream(), today, now, currentLibraryCount = 5)
            assertTrue("v$version must route to Legacy", inspected is BackupInspectResult.Legacy)
            assertEquals(version, (inspected as BackupInspectResult.Legacy).preview.schemaVersion)
        }

        // v4 fixture routes to V4
        val v4Result = BackupArchiveInspector.inspect(
            resource("backup/v4/valid-full.json").inputStream(),
            today,
            now,
            currentLibraryCount = 6
        )
        assertTrue(v4Result is BackupInspectResult.V4)
        val v4 = (v4Result as BackupInspectResult.V4).preview
        assertEquals(4, v4.schemaVersion)
        assertEquals(2, v4.movieCount)
        assertEquals(2, v4.seriesCount)
        assertEquals(3, v4.watchedEpisodeCount)
        assertEquals(6, v4.currentLibraryCount)

        // v4 with reordered root keys (movies before schemaVersion) still routes to V4
        val reorderedV4 =
            """{"movies":[{"tmdbId":1,"title":"M","favorite":true}],"series":[],"exportedAt":"2026-08-04T10:00:00Z","schemaVersion":4,"formatId":"bingee-backup"}"""
        val reorderedResult = BackupArchiveInspector.inspect(reorderedV4.byteInputStream(), today, now, 0)
        assertTrue(reorderedResult is BackupInspectResult.V4)
        assertEquals(1, (reorderedResult as BackupInspectResult.V4).preview.movieCount)

        // Unsupported version 5 rejected cleanly
        val unsupported =
            """{"formatId":"bingee-backup","schemaVersion":5,"exportedAt":"2026-08-04T10:00:00Z","movies":[],"series":[]}"""
        val unsupportedRes = BackupArchiveInspector.inspect(unsupported.byteInputStream(), today, now, 0)
        assertEquals(BackupFailureKind.UNSUPPORTED_VERSION, (unsupportedRes as BackupInspectResult.Failure).kind)
    }

    @Test
    fun inspectorHandlesSchemaVersionBeyond64KiBInAnyRootPropertyOrder() {
        // 1. v4 with >100 KiB of leading movies before schemaVersion, exportedAt, formatId.
        val paddingMovies = (1..1_500).joinToString(",") { i ->
            """{"tmdbId":$i,"title":"Leading Movie Title $i with padding text","addedAt":"2026-01-01T00:00:00Z"}"""
        }
        val lateSchemaV4 =
            """{"movies":[$paddingMovies],"series":[],"exportedAt":"2026-08-04T10:00:00Z","formatId":"bingee-backup","schemaVersion":4}"""
        val lateSchemaBytes = lateSchemaV4.toByteArray(Charsets.UTF_8)
        assertTrue("Payload must exceed 64 KiB before schemaVersion", lateSchemaBytes.size > 90_000)

        val streamRes = BackupArchiveInspector.inspect(lateSchemaBytes.inputStream(), today, now, 3)
        assertTrue("Stream inspect must route late schemaVersion=4 to V4", streamRes is BackupInspectResult.V4)
        assertEquals(1_500, (streamRes as BackupInspectResult.V4).preview.movieCount)

        val tempDir = Files.createTempDirectory("bingee-inspector-test").toFile()
        try {
            val file = File(tempDir, "late-v4.json").apply { writeBytes(lateSchemaBytes) }
            val fileRes = BackupArchiveInspector.inspect(file, today, now, 3)
            assertTrue("File inspect must route late schemaVersion=4 to V4", fileRes is BackupInspectResult.V4)
            assertEquals(1_500, (fileRes as BackupInspectResult.V4).preview.movieCount)

            // 2. v4 with >80 KiB leading unknown field + leading whitespace before schemaVersion.
            val bigWhitespace = " ".repeat(70_000)
            val lateWhitespaceV4 =
                """{$bigWhitespace"extra":"${"x".repeat(
                    4_000
                )}","movies":[],"series":[],"exportedAt":"2026-08-04T10:00:00Z","formatId":"bingee-backup","schemaVersion":4}"""
            val wsFile = File(tempDir, "ws-v4.json").apply { writeText(lateWhitespaceV4) }
            assertTrue(BackupArchiveInspector.inspect(wsFile, today, now, 0) is BackupInspectResult.V4)
            assertTrue(
                BackupArchiveInspector.inspect(lateWhitespaceV4.byteInputStream(), today, now, 0)
                    is BackupInspectResult.V4
            )

            // 3. Legacy v3 with >70 KiB unknown "movies" root key BEFORE schemaVersion=3 and data -> MUST route to Legacy!
            val legacyV3Bytes = BackupJsonCodec.encode(
                (BackupJsonCodec.parse(resource("backup/valid-full.json")) as BackupParseResult.Success)
                    .document.copy(schemaVersion = BACKUP_SCHEMA_VERSION)
            )
            val legacyObj = JsonParser.parseString(legacyV3Bytes.toString(Charsets.UTF_8)).asJsonObject
            val legacyWithLeadingMovies =
                """{"movies":[$paddingMovies],"data":${legacyObj["data"]},"exportedAt":${legacyObj["exportedAt"]},"formatId":"bingee-backup","schemaVersion":3}"""
            assertTrue(legacyWithLeadingMovies.length > 90_000)
            val legacyFile = File(tempDir, "late-v3.json").apply { writeText(legacyWithLeadingMovies) }
            val legacyFileRes = BackupArchiveInspector.inspect(legacyFile, today, now, 2)
            assertTrue(
                "Legacy v3 with leading unknown movies key must still route to Legacy",
                legacyFileRes is BackupInspectResult.Legacy
            )
            assertEquals(3, (legacyFileRes as BackupInspectResult.Legacy).preview.schemaVersion)
            assertTrue(
                BackupArchiveInspector.inspect(legacyWithLeadingMovies.byteInputStream(), today, now, 2)
                    is BackupInspectResult.Legacy
            )

            // 4. Unsupported version 5 beyond 64 KiB -> UNSUPPORTED_VERSION.
            val lateV5 =
                """{"movies":[$paddingMovies],"series":[],"exportedAt":"2026-08-04T10:00:00Z","formatId":"bingee-backup","schemaVersion":5}"""
            val v5File = File(tempDir, "late-v5.json").apply { writeText(lateV5) }
            assertEquals(
                BackupFailureKind.UNSUPPORTED_VERSION,
                (BackupArchiveInspector.inspect(v5File, today, now, 0) as BackupInspectResult.Failure).kind
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun twoPassStreamingDecoderHandlesWatchedEpisodesBeforeSeriesIdentityAndLargeSingleSeries() {
        val episodeCount = 20_000
        val tempFile = File.createTempFile("bingee-heavy-series-", ".json")
        try {
            tempFile.bufferedWriter(Charsets.UTF_8).use { w ->
                w.write("""{"series":[{"watchedEpisodes":[""")
                for (i in 1..episodeCount) {
                    if (i > 1) w.write(",")
                    val season = (i - 1) / 50 + 1
                    val ep = (i - 1) % 50 + 1
                    w.write(
                        """{"watchedAt":"2026-02-01T10:00:00Z","episode":$ep,"season":$season,"tmdbId":${100_000 + i}}"""
                    )
                }
                w.write(
                    """],"abandoned":true,"rating":{"updatedAt":"2026-05-01T00:00:00Z","ratedAt":"2026-04-01T00:00:00Z","value":9},"completedAt":"2026-06-01T00:00:00Z","watchedDate":"2026-05-30","addedAt":"2026-01-01T00:00:00Z","title":"Huge Reordered Series","tmdbId":777}],"movies":[],"exportedAt":"2026-08-04T10:00:00Z","schemaVersion":4,"formatId":"bingee-backup"}"""
                )
            }
            var headerReceived: BackupV4SeriesHeader? = null
            var streamedEpisodes = 0
            var endedCount = -1
            val visitor = object : BackupV4RecordVisitor {
                override fun onSeriesHeader(seriesIndex: Int, series: BackupV4SeriesHeader) {
                    assertEquals(0, seriesIndex)
                    headerReceived = series
                }

                override fun onWatchedEpisode(seriesIndex: Int, seriesTmdbId: Long, episode: BackupV4WatchedEpisode) {
                    assertEquals(0, seriesIndex)
                    assertEquals(777L, seriesTmdbId)
                    streamedEpisodes++
                }

                override fun onSeriesEpisodesEnd(seriesIndex: Int, seriesTmdbId: Long, watchedEpisodeCount: Int) {
                    assertEquals(777L, seriesTmdbId)
                    endedCount = watchedEpisodeCount
                }
            }
            val result = BackupV4JsonDecoder.decode(
                openInput = { tempFile.inputStream() },
                today = today,
                now = now,
                visitor = visitor
            ) as BackupV4DecodeResult.Success
            assertEquals(1, result.preview.seriesCount)
            assertEquals(episodeCount, result.preview.watchedEpisodeCount)
            assertEquals(777L, headerReceived?.tmdbId)
            assertEquals("Huge Reordered Series", headerReceived?.title)
            assertTrue(headerReceived?.abandoned == true)
            assertEquals(episodeCount, streamedEpisodes)
            assertEquals(episodeCount, endedCount)
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun stagingFileStoreAcquiresOnceComputesSha256DetectsTamperingAndHandlesErrors() = runBlocking {
        val tempRoot = Files.createTempDirectory("bingee-staging-test").toFile()
        try {
            val store = BackupStagingFileStore(tempRoot)
            val payload = resource("backup/v4/valid-full.json")
            val opens = AtomicInteger(0)

            // Non-seekable InputStream that forbids mark/reset and counts opens.
            val acquired = store.acquireFromStream(
                openStream = {
                    opens.incrementAndGet()
                    object : InputStream() {
                        private var pos = 0
                        override fun read(): Int = if (pos < payload.size) payload[pos++].toInt() and 0xFF else -1
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (pos >= payload.size) return -1
                            val n = minOf(len, 17, payload.size - pos)
                            System.arraycopy(payload, pos, b, off, n)
                            pos += n
                            return n
                        }
                        override fun markSupported(): Boolean = false
                        override fun reset() = throw IOException("Non-seekable stream")
                    }
                }
            )
            assertTrue(acquired is BackupAcquireResult.Success)
            assertEquals(1, opens.get())
            val staged = (acquired as BackupAcquireResult.Success).staged
            assertEquals(payload.size.toLong(), staged.byteCount)
            assertEquals(64, staged.sha256Hex.length)
            assertTrue(staged.verifyIntegrity())

            val orphan = File(staged.file.parentFile, "bingee-restore-old.json")
            orphan.writeText("old")
            assertTrue(orphan.setLastModified(staged.file.lastModified() - 10_000))
            store.cleanupBefore(staged.file.lastModified())
            assertFalse(orphan.exists())
            assertTrue(staged.verifyIntegrity())

            // Tampering with staged file breaks SHA-256 verification.
            staged.file.appendBytes(byteArrayOf(' '.code.toByte()))
            assertFalse(staged.verifyIntegrity())
            staged.delete()

            // Exceeding maxBytes deletes partial temp file and returns TOO_LARGE.
            val tooLarge = store.acquireFromStream({ payload.inputStream() }, maxBytes = 10L)
            assertEquals(BackupFailureKind.TOO_LARGE, (tooLarge as BackupAcquireResult.Failure).kind)
            assertTrue(File(tempRoot, "restore").listFiles().orEmpty().isEmpty())

            // ENOSPC maps to INSUFFICIENT_STORAGE and leaves no partial file.
            val noSpace = store.acquireFromStream({
                object : InputStream() {
                    override fun read(): Int = throw IOException("write failed: ENOSPC (No space left on device)")
                }
            })
            assertEquals(BackupFailureKind.INSUFFICIENT_STORAGE, (noSpace as BackupAcquireResult.Failure).kind)
            assertTrue(File(tempRoot, "restore").listFiles().orEmpty().isEmpty())

            // Generic I/O failure maps to UNREADABLE and leaves no partial file.
            val ioFail = store.acquireFromStream({
                object : InputStream() {
                    override fun read(): Int = throw IOException("Provider disconnected")
                }
            })
            assertEquals(BackupFailureKind.UNREADABLE, (ioFail as BackupAcquireResult.Failure).kind)
            assertTrue(File(tempRoot, "restore").listFiles().orEmpty().isEmpty())

            // Cancellation cleans up partial file.
            var cancelled = false
            val job = launch {
                store.acquireFromStream({
                    object : InputStream() {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            this@launch.cancel()
                            b[off] = '{'.code.toByte()
                            return 1
                        }
                        override fun read(): Int = '{'.code
                    }
                })
            }
            job.join()
            cancelled = job.isCancelled
            assertTrue(cancelled)
            assertTrue(File(tempRoot, "restore").listFiles().orEmpty().isEmpty())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun primitiveLongCollectionsHandleGrowthAndClearAccurately() {
        val set = PositiveLongHashSet()
        for (i in 1L..5_000L) {
            assertTrue(set.add(i))
            assertFalse(set.add(i))
        }
        assertEquals(5_000, set.size)
        for (i in 1L..5_000L) assertTrue(set.contains(i))
        assertFalse(set.contains(5_001L))
        set.clear()
        assertEquals(0, set.size)
        assertFalse(set.contains(1L))
        assertTrue(set.add(1L))

        val map = PositiveLongLongMap()
        for (i in 1L..2_000L) {
            assertEquals(0L, map.putIfAbsent(i, i * 10L))
            assertEquals(i * 10L, map.putIfAbsent(i, i * 20L))
        }
        assertEquals(2_000, map.size)
        map.clear()
        assertEquals(0, map.size)
        assertEquals(0L, map.putIfAbsent(1L, 99L))
    }

    @Test
    fun rejectsLargeStringBeforeReadingItsTail() {
        val input = ("{\"title\":\"" + "x".repeat(200_000)).byteInputStream()
        val result = BackupV4JsonDecoder.decode(input, today, now)
        assertTrue(result is BackupV4DecodeResult.Failure)
        assertTrue(input.available() > 100_000)
    }

    @Test
    fun queuedPersonalWriteCannotCrossRestore() = runBlocking {
        val generation = RestoreGeneration()
        generation.restoreMutex.lock()
        var written = false
        val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            generation.personalWrite {
                written = true
                com.cydoniancitizen.bingee.core.result.AppResult.Success(Unit)
            }
        }
        generation.beginRestore()
        generation.endRestore()
        generation.restoreMutex.unlock()
        job.join()
        assertFalse(written)
    }

    private fun richDocument(): BackupV4Document = BackupV4Document(
        exportedAt = exportedAt,
        movies = listOf(
            BackupV4Movie(
                tmdbId = 1399L,
                title = "Luce — 東京 🎬",
                year = 2025,
                addedAt = Instant.parse("2026-01-02T03:04:05Z"),
                favorite = true,
                favoriteAddedAt = Instant.parse("2026-02-03T04:05:06.789Z"),
                watchedAt = Instant.parse("2026-02-02T03:04:05.123456Z"),
                watchedDate = LocalDate.of(2026, 2, 1),
                rating = BackupV4Rating(
                    value = 9,
                    ratedAt = Instant.parse("2026-02-04T03:04:05Z"),
                    updatedAt = Instant.parse("2026-03-04T03:04:05Z")
                )
            ),
            BackupV4Movie(
                tmdbId = 600L,
                title = "Out of Library Favorite",
                favorite = true,
                favoriteAddedAt = null,
                rating = BackupV4Rating(
                    value = 7,
                    ratedAt = Instant.parse("2026-02-05T03:04:05Z")
                )
            )
        ),
        series = listOf(
            BackupV4Series(
                header = BackupV4SeriesHeader(
                    tmdbId = 1399L,
                    title = "Series Ω",
                    year = 2024,
                    addedAt = Instant.parse("2026-01-03T03:04:05Z"),
                    completedAt = Instant.parse("2026-08-03T12:00:00Z"),
                    watchedDate = LocalDate.of(2026, 8, 2),
                    abandoned = true,
                    rating = BackupV4Rating(
                        value = 8,
                        ratedAt = Instant.parse("2026-02-06T03:04:05Z")
                    )
                ),
                watchedEpisodes = listOf(
                    BackupV4WatchedEpisode(2201L, 0, 1, Instant.parse("2026-02-03T03:04:05.000000001Z")),
                    BackupV4WatchedEpisode(2202L, 1, 1, Instant.parse("2026-02-03T04:04:05Z"))
                )
            ),
            BackupV4Series(
                header = BackupV4SeriesHeader(
                    tmdbId = 202L,
                    title = "Out of Library Watched Only"
                ),
                watchedEpisodes = listOf(
                    BackupV4WatchedEpisode(BackupV4Limits.MAX_TMDB_ID, 1, 2, Instant.parse("2026-02-07T03:04:05Z"))
                )
            ),
            BackupV4Series(
                header = BackupV4SeriesHeader(
                    tmdbId = 303L,
                    title = "In Library Only",
                    addedAt = Instant.parse("2026-03-01T00:00:00Z"),
                    favorite = true
                ),
                watchedEpisodes = emptyList()
            )
        )
    )

    private fun encodeBytes(document: BackupV4Document): ByteArray {
        val output = ByteArrayOutputStream()
        BackupV4JsonWriter.writeDocument(output, document)
        return output.toByteArray()
    }

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(name)) { "Missing test resource: $name" }
            .use { it.readBytes() }

    private class CollectingVisitor : BackupV4RecordVisitor {
        val movies = mutableListOf<BackupV4Movie>()
        val series = mutableListOf<BackupV4Series>()
        private val headers = mutableListOf<BackupV4SeriesHeader>()
        private val episodesByIndex = mutableMapOf<Int, MutableList<BackupV4WatchedEpisode>>()

        override fun onMovie(movie: BackupV4Movie) {
            movies.add(movie)
        }

        override fun onSeriesHeader(seriesIndex: Int, series: BackupV4SeriesHeader) {
            assertEquals(headers.size, seriesIndex)
            headers.add(series)
            episodesByIndex[seriesIndex] = mutableListOf()
        }

        override fun onWatchedEpisode(seriesIndex: Int, seriesTmdbId: Long, episode: BackupV4WatchedEpisode) {
            assertEquals(headers[seriesIndex].tmdbId, seriesTmdbId)
            episodesByIndex.getValue(seriesIndex).add(episode)
        }

        override fun onSeriesEpisodesEnd(seriesIndex: Int, seriesTmdbId: Long, watchedEpisodeCount: Int) {
            val eps = episodesByIndex.getValue(seriesIndex)
            assertEquals(watchedEpisodeCount, eps.size)
            series.add(BackupV4Series(headers[seriesIndex], eps))
        }
    }

    // Covers the Draft 2020-12 keywords used by bingee-backup-v4.schema.json.
    private fun validateV4Schema(
        schema: JsonElement,
        value: JsonElement,
        root: JsonObject,
        path: String
    ): List<String> {
        val resolved = schema.asJsonObject.get("\$ref")?.let { ref ->
            ref.asString.removePrefix("#/").split('/').fold(root as JsonElement) { current, part ->
                current.asJsonObject.get(part)!!
            }
        } ?: schema
        val def = resolved.asJsonObject
        val errors = mutableListOf<String>()
        val types = def.get("type")?.let { type ->
            if (type.isJsonArray) type.asJsonArray.map { it.asString } else listOf(type.asString)
        }
        if (types != null && types.none { matchesType(value, it) }) {
            return listOf("$path: type")
        }
        def.get("const")?.let { if (it != value) errors += "$path: const" }
        if (value.isJsonObject) {
            val obj = value.asJsonObject
            def.getAsJsonArray("required")?.forEach { req ->
                if (!obj.has(req.asString)) errors += "$path.${req.asString}: required"
            }
            def.getAsJsonObject("dependentRequired")?.entrySet()?.forEach { (key, deps) ->
                if (obj.has(key)) {
                    deps.asJsonArray.forEach { dep ->
                        if (!obj.has(dep.asString)) errors += "$path.${dep.asString}: dependentRequired($key)"
                    }
                }
            }
            val props = def.getAsJsonObject("properties")
            props?.entrySet()?.forEach { (name, propSchema) ->
                if (obj.has(name)) {
                    errors += validateV4Schema(propSchema, obj.get(name), root, "$path.$name")
                }
            }
        }
        def.getAsJsonArray("allOf")?.forEachIndexed { idx, branch ->
            errors += validateV4Schema(branch, value, root, "$path.allOf[$idx]")
        }
        def.getAsJsonArray("anyOf")?.let { branches ->
            if (branches.none { validateV4Schema(it, value, root, path).isEmpty() }) {
                errors += "$path: anyOf"
            }
        }
        def.get("if")?.let { ifSchema ->
            if (validateV4Schema(ifSchema, value, root, path).isEmpty()) {
                def.get("then")?.let { thenSchema ->
                    errors += validateV4Schema(thenSchema, value, root, "$path.then")
                }
            }
        }
        if (value.isJsonArray) {
            val arr = value.asJsonArray
            def.get("minItems")?.let { if (arr.size() < it.asInt) errors += "$path: minItems" }
            def.get("maxItems")?.let { if (arr.size() > it.asInt) errors += "$path: maxItems" }
            def.get("items")?.let { itemSchema ->
                arr.forEachIndexed { i, item -> errors += validateV4Schema(itemSchema, item, root, "$path[$i]") }
            }
        }
        if (value.isJsonPrimitive && value.asJsonPrimitive.isString) {
            val str = value.asString
            def.get("minLength")?.let { if (str.length < it.asInt) errors += "$path: minLength" }
            def.get("maxLength")?.let { if (str.length > it.asInt) errors += "$path: maxLength" }
            def.get("pattern")?.let { if (!Regex(it.asString).containsMatchIn(str)) errors += "$path: pattern" }
            when (def.get("format")?.asString) {
                "date" -> if (BackupV4TimeCodec.parseLocalDateOrNull(str) == null) errors += "$path: date"
                "date-time" -> if (BackupV4TimeCodec.parseUtcInstantOrNull(str) == null) errors += "$path: date-time"
            }
        }
        if (value.isJsonPrimitive && value.asJsonPrimitive.isNumber) {
            val num = value.asLong
            def.get("minimum")?.let { if (num < it.asLong) errors += "$path: minimum" }
            def.get("maximum")?.let { if (num > it.asLong) errors += "$path: maximum" }
        }
        return errors
    }

    private fun matchesType(value: JsonElement, type: String): Boolean = when (type) {
        "object" -> value.isJsonObject
        "array" -> value.isJsonArray
        "string" -> value.isJsonPrimitive && value.asJsonPrimitive.isString
        "integer" ->
            value.isJsonPrimitive && value.asJsonPrimitive.isNumber &&
                runCatching { value.asString.toLong() }.isSuccess
        "number" -> value.isJsonPrimitive && value.asJsonPrimitive.isNumber
        "boolean" -> value.isJsonPrimitive && value.asJsonPrimitive.isBoolean
        "null" -> value.isJsonNull
        else -> false
    }
}
