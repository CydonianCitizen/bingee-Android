package com.cydoniancitizen.bingee.data.tmdb

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tracks TMDB HTTP 429 rate-limit windows across concurrent requests so background workers
 * honor `Retry-After` (both delay-seconds and HTTP-date) instead of assuming default backoff.
 */
@Singleton
internal class TmdbRateLimitTracker(private val clock: Clock, private val file: File? = null) {
    @Inject
    constructor(clock: Clock, @ApplicationContext context: Context) :
        this(clock, File(context.noBackupFilesDir, "tmdb-retry-after"))

    private var retryNotBefore = runCatching { file?.readText()?.let(Instant::parse) }.getOrNull()

    @Synchronized
    fun recordRateLimited(retryAfterHeader: String?): Instant {
        val now = clock.instant()
        val parsed = parseRetryAfterInstant(retryAfterHeader, now)
        val deadline = parsed ?: now.plus(DEFAULT_RETRY_AFTER)
        retryNotBefore?.takeIf { it >= deadline }?.let { return it }
        retryNotBefore = deadline
        runCatching { file?.writeText(deadline.toString()) }
        return deadline
    }

    @Synchronized
    fun currentDeadline(now: Instant = clock.instant()): Instant? = retryNotBefore?.takeIf { it.isAfter(now) }

    fun remainingDelay(now: Instant = clock.instant()): Duration? =
        currentDeadline(now)?.let { Duration.between(now, it).coerceAtLeast(Duration.ZERO) }

    companion object {
        val DEFAULT_RETRY_AFTER: Duration = Duration.ofSeconds(30)

        fun parseRetryAfterInstant(headerValue: String?, now: Instant): Instant? {
            val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val seconds = trimmed.toLongOrNull()
            if (seconds != null) {
                if (seconds <= 0L) return now.plusSeconds(1)
                return now.plusSeconds(seconds.coerceAtMost(Instant.MAX.epochSecond - now.epochSecond))
            }
            return try {
                val parsed = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
                when {
                    !parsed.isAfter(now) -> now.plusSeconds(1)
                    else -> parsed
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}
