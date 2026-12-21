package com.cydoniancitizen.bingee.data.importexport

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CancellationException

internal sealed interface BackupInspectResult {
    data class Legacy(val plan: ValidatedBackupPlan, val preview: BackupPreview) : BackupInspectResult

    data class V4(val preview: BackupV4Preview) : BackupInspectResult

    data class Failure(val kind: BackupFailureKind) : BackupInspectResult
}

/**
 * Unified streaming entry point that dispatches v1/v2/v3 backups to the preserved legacy
 * [BackupJsonCodec] + [BackupValidator] pipeline and v4 backups to [BackupV4JsonDecoder]
 * without imposing any root property ordering (even when `schemaVersion` appears beyond 64 KiB).
 */
internal object BackupArchiveInspector {
    private const val PEEK_BUFFER_BYTES = 64 * 1024
    private const val SPILL_COPY_BUFFER_BYTES = 64 * 1024

    /**
     * Inspects a private file source by performing a bounded O(1)-memory root key scan for
     * `schemaVersion` across arbitrary property ordering and file sizes, then re-opening the file
     * for the exact version-specific parser.
     */
    fun inspect(
        file: File,
        today: LocalDate,
        now: Instant,
        currentLibraryCount: Int,
        sourceSha256: String = "",
        sourceByteCount: Long = file.length()
    ): BackupInspectResult {
        if (!file.isFile) return BackupInspectResult.Failure(BackupFailureKind.UNREADABLE)
        if (file.length() > BackupV4Limits.MAX_BACKUP_BYTES) {
            return BackupInspectResult.Failure(BackupFailureKind.TOO_LARGE)
        }
        val route = try {
            FileInputStream(file).use { fis ->
                detectRouteFromFullStream(fis, BackupV4Limits.MAX_BACKUP_BYTES)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: IOException) {
            return BackupInspectResult.Failure(BackupFailureKind.UNREADABLE)
        } catch (_: SecurityException) {
            return BackupInspectResult.Failure(BackupFailureKind.UNREADABLE)
        }
        return when (route) {
            is RouteScan.Failure -> BackupInspectResult.Failure(route.kind)
            RouteScan.V4 -> try {
                FileInputStream(file).use { fis ->
                    inspectV4(fis, today, now, currentLibraryCount)
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: IOException) {
                BackupInspectResult.Failure(BackupFailureKind.UNREADABLE)
            }
            RouteScan.LEGACY -> try {
                FileInputStream(file).use { fis ->
                    inspectLegacy(fis, today, now, currentLibraryCount, sourceSha256, sourceByteCount)
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: IOException) {
                BackupInspectResult.Failure(BackupFailureKind.UNREADABLE)
            }
        }
    }

    /**
     * Inspects an arbitrary [InputStream]. Uses a 64 KiB peek buffer for the common fast path;
     * if `schemaVersion` has not appeared within the first 64 KiB, spills to a temporary file
     * (bounded by [BackupV4Limits.MAX_BACKUP_BYTES]) so any root property ordering is supported
     * without assuming an early header position.
     */
    fun inspect(
        input: InputStream,
        today: LocalDate,
        now: Instant,
        currentLibraryCount: Int,
        spillDirectory: File? = null
    ): BackupInspectResult {
        val buffered = BufferedInputStream(input, PEEK_BUFFER_BYTES + 1)
        buffered.mark(PEEK_BUFFER_BYTES + 1)
        val probe = ByteArray(PEEK_BUFFER_BYTES)
        var probeRead = 0
        try {
            while (probeRead < probe.size) {
                val count = buffered.read(probe, probeRead, probe.size - probeRead)
                if (count <= 0) break
                probeRead += count
            }
            buffered.reset()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: IOException) {
            return BackupInspectResult.Failure(BackupFailureKind.UNREADABLE)
        }

        val prefixDecision = detectRouteInPrefix(probe, probeRead, completeDocument = probeRead < PEEK_BUFFER_BYTES)
        return when (prefixDecision) {
            PrefixRoute.V4 -> inspectV4(buffered, today, now, currentLibraryCount)
            PrefixRoute.LEGACY -> inspectLegacy(buffered, today, now, currentLibraryCount, "", 0L)
            PrefixRoute.NEEDS_FULL_SCAN -> inspectViaSpillFile(
                buffered,
                today,
                now,
                currentLibraryCount,
                spillDirectory
            )
        }
    }

    private fun inspectViaSpillFile(
        input: InputStream,
        today: LocalDate,
        now: Instant,
        currentLibraryCount: Int,
        spillDirectory: File?
    ): BackupInspectResult {
        var tempFile: File? = null
        return try {
            val file = if (spillDirectory != null) {
                spillDirectory.mkdirs()
                File.createTempFile("bingee-inspect-", ".json", spillDirectory)
            } else {
                File.createTempFile("bingee-inspect-", ".json")
            }
            tempFile = file
            val buffer = ByteArray(SPILL_COPY_BUFFER_BYTES)
            var total = 0L
            FileOutputStream(file).use { out ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > BackupV4Limits.MAX_BACKUP_BYTES) {
                        return BackupInspectResult.Failure(BackupFailureKind.TOO_LARGE)
                    }
                    out.write(buffer, 0, read)
                }
                out.flush()
            }
            inspect(file, today, now, currentLibraryCount)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            val kind = if (failure.isInsufficientStorageError()) {
                BackupFailureKind.INSUFFICIENT_STORAGE
            } else {
                BackupFailureKind.UNREADABLE
            }
            BackupInspectResult.Failure(kind)
        } finally {
            tempFile?.delete()
        }
    }

    private fun inspectV4(
        input: InputStream,
        today: LocalDate,
        now: Instant,
        currentLibraryCount: Int
    ): BackupInspectResult = when (
        val decoded = BackupV4JsonDecoder.decode(
            input = input,
            today = today,
            now = now,
            currentLibraryCount = currentLibraryCount
        )
    ) {
        is BackupV4DecodeResult.Success -> BackupInspectResult.V4(decoded.preview)
        is BackupV4DecodeResult.Failure -> BackupInspectResult.Failure(decoded.failure.kind)
    }

    private fun inspectLegacy(
        input: InputStream,
        today: LocalDate,
        now: Instant,
        currentLibraryCount: Int,
        sourceSha256: String,
        sourceByteCount: Long
    ): BackupInspectResult = when (val parsed = BackupJsonCodec.parse(input)) {
        is BackupParseResult.Failure -> BackupInspectResult.Failure(parsed.failure.kind)
        is BackupParseResult.Success -> when (val validation = BackupValidator.validate(parsed.document, today, now)) {
            is BackupValidationResult.Failure -> BackupInspectResult.Failure(validation.failure.kind)
            is BackupValidationResult.Success -> BackupInspectResult.Legacy(
                plan = validation.plan,
                preview = BackupValidator.preview(
                    plan = validation.plan,
                    currentLibraryCount = currentLibraryCount,
                    sourceSha256 = sourceSha256,
                    sourceByteCount = sourceByteCount
                )
            )
        }
    }

    private enum class PrefixRoute { LEGACY, V4, NEEDS_FULL_SCAN }

    private sealed interface RouteScan {
        data object LEGACY : RouteScan

        data object V4 : RouteScan

        data class Failure(val kind: BackupFailureKind) : RouteScan
    }

    /**
     * Scans only the 64 KiB prefix. Returns a definitive route ONLY if `schemaVersion` was found
     * (or if the entire document fit inside the 64 KiB prefix); otherwise returns [PrefixRoute.NEEDS_FULL_SCAN]
     * so we never misroute based on an arbitrary key order or large leading property.
     */
    private fun detectRouteInPrefix(prefix: ByteArray, length: Int, completeDocument: Boolean): PrefixRoute {
        if (length == 0) return PrefixRoute.LEGACY
        var sawMoviesOrSeries = false
        var sawData = false
        return try {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val reader = JsonReader(InputStreamReader(ByteArrayInputStream(prefix, 0, length), decoder))
            reader.strictness = Strictness.LENIENT
            if (reader.peek() != JsonToken.BEGIN_OBJECT) return PrefixRoute.LEGACY
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "schemaVersion" -> {
                        val route = classifySchemaVersion(reader)
                        // If the document is longer than the 64 KiB prefix, ensure a delimiter follows
                        // the version token inside the prefix so a truncated number (e.g. "4" of "40")
                        // cannot be misclassified.
                        if (!completeDocument) reader.peek()
                        return route.toPrefixRoute()
                    }
                    "movies", "series" -> {
                        sawMoviesOrSeries = true
                        reader.skipValue()
                    }
                    "data" -> {
                        sawData = true
                        reader.skipValue()
                    }
                    else -> reader.skipValue()
                }
            }
            when {
                !completeDocument -> PrefixRoute.NEEDS_FULL_SCAN
                sawMoviesOrSeries && !sawData -> PrefixRoute.V4
                else -> PrefixRoute.LEGACY
            }
        } catch (_: EOFException) {
            if (completeDocument) PrefixRoute.LEGACY else PrefixRoute.NEEDS_FULL_SCAN
        } catch (_: CharacterCodingException) {
            // A multi-byte UTF-8 character may have been split right at the 64 KiB boundary.
            if (completeDocument) PrefixRoute.LEGACY else PrefixRoute.NEEDS_FULL_SCAN
        } catch (_: Exception) {
            if (completeDocument) PrefixRoute.LEGACY else PrefixRoute.NEEDS_FULL_SCAN
        }
    }

    /**
     * Scans root properties across an entire stream (bounded by [maxBytes]) in O(1) memory until
     * `schemaVersion` is located, supporting any root property ordering regardless of file size.
     */
    private fun detectRouteFromFullStream(input: InputStream, maxBytes: Long): RouteScan {
        var sawMoviesOrSeries = false
        var sawData = false
        var sawSchemaVersion = false
        var versionRoute: RouteScan? = null
        return try {
            val bounded = RouteByteLimitStream(input, maxBytes)
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val reader = JsonReader(BackupTokenReader(InputStreamReader(bounded, decoder)))
            reader.strictness = Strictness.LENIENT
            val first = try {
                reader.peek()
            } catch (_: EOFException) {
                return RouteScan.LEGACY
            }
            if (first != JsonToken.BEGIN_OBJECT) return RouteScan.LEGACY
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "schemaVersion" -> {
                        sawSchemaVersion = true
                        versionRoute = classifySchemaVersion(reader)
                        // Stop scanning immediately once schemaVersion is known!
                        return versionRoute
                    }
                    "movies", "series" -> {
                        sawMoviesOrSeries = true
                        reader.skipValue()
                    }
                    "data" -> {
                        sawData = true
                        reader.skipValue()
                    }
                    else -> reader.skipValue()
                }
            }
            when {
                sawSchemaVersion && versionRoute != null -> versionRoute
                sawMoviesOrSeries && !sawData -> RouteScan.V4
                else -> RouteScan.LEGACY
            }
        } catch (failure: BackupParseFailure) {
            RouteScan.Failure(failure.kind)
        } catch (_: CharacterCodingException) {
            RouteScan.Failure(BackupFailureKind.INVALID_UTF8)
        } catch (_: Exception) {
            if (sawMoviesOrSeries && !sawData) RouteScan.V4 else RouteScan.LEGACY
        }
    }

    private fun classifySchemaVersion(reader: JsonReader): RouteScan {
        if (reader.peek() != JsonToken.NUMBER) return RouteScan.LEGACY
        val raw = reader.nextString()
        val parsed = raw.toLongOrNull() ?: return RouteScan.LEGACY
        return when {
            parsed == BACKUP_SCHEMA_VERSION_V4.toLong() -> RouteScan.V4
            parsed in BACKUP_SCHEMA_VERSION_V1.toLong()..BACKUP_SCHEMA_VERSION.toLong() -> RouteScan.LEGACY
            // Unsupported version (e.g. 5, 0, -1): route to V4 decoder which accepts up to 512 MiB
            // and cleanly reports UNSUPPORTED_VERSION without hitting legacy's 50 MiB cap.
            else -> RouteScan.V4
        }
    }

    private fun RouteScan.toPrefixRoute(): PrefixRoute = when (this) {
        RouteScan.V4 -> PrefixRoute.V4
        RouteScan.LEGACY -> PrefixRoute.LEGACY
        is RouteScan.Failure -> PrefixRoute.LEGACY
    }

    private class RouteByteLimitStream(source: InputStream, private var remaining: Long) : FilterInputStream(source) {
        override fun read(): Int {
            val value = super.read()
            if (value >= 0) consume(1)
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val allowed = minOf(length.toLong(), remaining + 1L).toInt()
            val count = super.read(buffer, offset, allowed)
            if (count > 0) consume(count)
            return count
        }

        private fun consume(count: Int) {
            if (count.toLong() > remaining) throw BackupParseFailure(BackupFailureKind.TOO_LARGE)
            remaining -= count.toLong()
        }
    }
}
