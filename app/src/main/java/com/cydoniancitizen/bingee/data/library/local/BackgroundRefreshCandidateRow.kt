package com.cydoniancitizen.bingee.data.library.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import java.time.Instant

internal data class BackgroundRefreshCandidateRow(
    @ColumnInfo(name = "local_media_id") val localMediaId: Long,
    val source: MediaSource,
    @ColumnInfo(name = "external_id") val externalId: String,
    @ColumnInfo(name = "media_type") val mediaType: MediaType
)

internal data class MetadataBackfillCandidateRow(
    @ColumnInfo(name = "local_media_id") val localMediaId: Long,
    val source: MediaSource,
    @ColumnInfo(name = "external_id") val externalId: String,
    @ColumnInfo(name = "media_type") val mediaType: MediaType,
    @ColumnInfo(name = "in_library") val inLibrary: Boolean,
    @ColumnInfo(name = "attempted_at") val attemptedAt: Instant?
)

internal data class MetadataBackfillStatusRow(
    @ColumnInfo(name = "pending_count") val pendingCount: Int,
    @ColumnInfo(name = "unavailable_count") val unavailableCount: Int,
    @ColumnInfo(name = "unauthorized_count") val unauthorizedCount: Int,
    @ColumnInfo(name = "network_error_count") val networkErrorCount: Int,
    @ColumnInfo(name = "rate_limited_count") val rateLimitedCount: Int
)

internal object MetadataBackfillErrorCodes {
    const val NOT_FOUND = "NOT_FOUND"
    const val UNAUTHORIZED = "UNAUTHORIZED"
    const val RATE_LIMITED = "RATE_LIMITED"
    const val NETWORK_UNAVAILABLE = "NETWORK_UNAVAILABLE"
    const val REMOTE_SERVICE_FAILURE = "REMOTE_SERVICE_FAILURE"
    const val INVALID_RESPONSE = "INVALID_RESPONSE"
    const val IDENTITY_CONFLICT = "IDENTITY_CONFLICT"
}

/**
 * Prioritizes in-library works missing metadata over out-of-library personal works while preventing
 * starvation from either failing/multi-season in-library works (all unattempted precede retried) or
 * large/continuous in-library queues (reserves at least 20% / 1 slot for out-of-library when `limit >= 4`).
 */
internal fun selectFairMetadataBackfillBatch(
    inLibrary: List<MetadataBackfillCandidateRow>,
    outOfLibrary: List<MetadataBackfillCandidateRow>,
    limit: Int
): List<MetadataBackfillCandidateRow> {
    if (limit <= 0) return emptyList()
    val (unattemptedIn, retriedIn) = inLibrary.partition { it.attemptedAt == null }
    val (unattemptedOut, retriedOut) = outOfLibrary.partition { it.attemptedAt == null }

    val selected = ArrayList<MetadataBackfillCandidateRow>(minOf(limit, inLibrary.size + outOfLibrary.size))
    appendFairTier(selected, unattemptedIn, unattemptedOut, limit)
    if (selected.size < limit) {
        appendFairTier(selected, retriedIn, retriedOut, limit)
    }
    return selected
}

private fun appendFairTier(
    destination: MutableList<MetadataBackfillCandidateRow>,
    inLibraryTier: List<MetadataBackfillCandidateRow>,
    outOfLibraryTier: List<MetadataBackfillCandidateRow>,
    totalLimit: Int
) {
    val remaining = totalLimit - destination.size
    if (remaining <= 0) return
    val reservedOut = if (remaining >= 4 && outOfLibraryTier.isNotEmpty()) {
        minOf(outOfLibraryTier.size, maxOf(1, remaining / 5))
    } else {
        0
    }
    val initialInCount = minOf(inLibraryTier.size, remaining - reservedOut)
    destination.addAll(inLibraryTier.subList(0, initialInCount))

    val afterIn = totalLimit - destination.size
    val outCount = minOf(outOfLibraryTier.size, afterIn)
    destination.addAll(outOfLibraryTier.subList(0, outCount))

    val leftover = totalLimit - destination.size
    if (leftover > 0 && initialInCount < inLibraryTier.size) {
        val extraIn = minOf(inLibraryTier.size - initialInCount, leftover)
        destination.addAll(inLibraryTier.subList(initialInCount, initialInCount + extraIn))
    }
}

/** When background refresh last picked a title, whatever the outcome. Success stays in `details_fetched_at`. */
@Entity(
    tableName = "background_refresh_attempts",
    foreignKeys = [
        ForeignKey(
            entity = MediaEntity::class,
            parentColumns = ["local_media_id"],
            childColumns = ["local_media_id"],
            onDelete = ForeignKey.CASCADE
        )
    ]
)
internal data class BackgroundRefreshAttemptEntity(
    @PrimaryKey
    @ColumnInfo(name = "local_media_id")
    val localMediaId: Long,
    @ColumnInfo(name = "attempted_at")
    val attemptedAt: Instant,
    @ColumnInfo(name = "last_error")
    val lastError: String? = null,
    @ColumnInfo(name = "next_retry_at")
    val nextRetryAt: Instant? = null
)
