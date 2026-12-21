package com.cydoniancitizen.bingee.data.importexport

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Strict RFC 3339 UTC timestamp and ISO-8601 civil date codec for Backup JSON v4.
 *
 * Portable bounds: years 0001..9999 inclusive, UTC 'Z' suffix, 0..9 fractional second digits.
 * Avoiding float epochs and extended years guarantees lossless cross-platform portability.
 */
internal object BackupV4TimeCodec {
    private val MIN_INSTANT: Instant = Instant.parse("0001-01-01T00:00:00Z")
    private val MAX_INSTANT: Instant = Instant.parse("9999-12-31T23:59:59.999999999Z")
    private const val MIN_YEAR = 1
    private const val MAX_YEAR = 9999

    fun isPortableInstant(instant: Instant): Boolean = !instant.isBefore(MIN_INSTANT) && !instant.isAfter(MAX_INSTANT)

    fun isPortableDate(date: LocalDate): Boolean = date.year in MIN_YEAR..MAX_YEAR

    fun formatUtcInstant(instant: Instant): String {
        if (!isPortableInstant(instant)) throw BackupExportFailure(BackupFailureKind.VALIDATION)
        return instant.toString()
    }

    fun formatLocalDate(date: LocalDate): String {
        if (!isPortableDate(date)) throw BackupExportFailure(BackupFailureKind.VALIDATION)
        return date.toString()
    }

    /**
     * Parses strict RFC 3339 UTC timestamps: `YYYY-MM-DDTHH:MM:SS[.f{1,9}]Z`, years 0001..9999.
     * Rejects offsets, lowercase 'z', missing/extra fraction digits, leap seconds, and invalid dates.
     */
    fun parseUtcInstantOrNull(raw: String): Instant? {
        val len = raw.length
        if (len < 20 || len > BackupV4Limits.MAX_TIMESTAMP_LENGTH) return null
        if (raw[4] != '-' || raw[7] != '-' || raw[10] != 'T' || raw[13] != ':' || raw[16] != ':') return null
        if (raw[len - 1] != 'Z') return null

        val year = parseDigits(raw, 0, 4) ?: return null
        if (year < MIN_YEAR) return null
        val month = parseDigits(raw, 5, 7) ?: return null
        val day = parseDigits(raw, 8, 10) ?: return null
        val hour = parseDigits(raw, 11, 13) ?: return null
        val minute = parseDigits(raw, 14, 16) ?: return null
        val second = parseDigits(raw, 17, 19) ?: return null

        val nanos = when (len) {
            20 -> 0
            else -> {
                if (raw[19] != '.') return null
                val fracDigits = len - 21
                if (fracDigits !in 1..9) return null
                val rawFrac = parseDigits(raw, 20, len - 1) ?: return null
                rawFrac * POW10[9 - fracDigits]
            }
        }
        return try {
            LocalDate.of(year, month, day).atTime(hour, minute, second, nanos).toInstant(ZoneOffset.UTC)
        } catch (_: DateTimeException) {
            null
        }
    }

    /** Parses strict ISO-8601 civil dates: `YYYY-MM-DD`, years 0001..9999. */
    fun parseLocalDateOrNull(raw: String): LocalDate? {
        if (raw.length != 10) return null
        if (raw[4] != '-' || raw[7] != '-') return null
        val year = parseDigits(raw, 0, 4) ?: return null
        if (year < MIN_YEAR) return null
        val month = parseDigits(raw, 5, 7) ?: return null
        val day = parseDigits(raw, 8, 10) ?: return null
        return try {
            LocalDate.of(year, month, day)
        } catch (_: DateTimeException) {
            null
        }
    }

    private fun parseDigits(text: String, start: Int, end: Int): Int? {
        var acc = 0
        for (i in start until end) {
            val d = text[i] - '0'
            if (d !in 0..9) return null
            acc = acc * 10 + d
        }
        return acc
    }

    private val POW10 = intArrayOf(
        1,
        10,
        100,
        1_000,
        10_000,
        100_000,
        1_000_000,
        10_000_000,
        100_000_000,
        1_000_000_000
    )
}
