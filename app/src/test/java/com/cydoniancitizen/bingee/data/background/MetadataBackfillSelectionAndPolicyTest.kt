package com.cydoniancitizen.bingee.data.background

import com.cydoniancitizen.bingee.core.credential.TmdbCredential
import com.cydoniancitizen.bingee.core.credential.TmdbCredentialValidator
import com.cydoniancitizen.bingee.core.model.CachedSeason
import com.cydoniancitizen.bingee.core.model.ExternalMediaRef
import com.cydoniancitizen.bingee.core.model.MediaSource
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.core.model.Season
import com.cydoniancitizen.bingee.core.model.SeasonProgress
import com.cydoniancitizen.bingee.core.result.AppError
import com.cydoniancitizen.bingee.core.result.AppResult
import com.cydoniancitizen.bingee.data.credential.DefaultTmdbCredentialRepository
import com.cydoniancitizen.bingee.data.credential.TmdbCredentialStore
import com.cydoniancitizen.bingee.data.library.local.MetadataBackfillCandidateRow
import com.cydoniancitizen.bingee.data.library.local.selectFairMetadataBackfillBatch
import com.cydoniancitizen.bingee.data.tmdb.auth.TmdbCredentialRemoteValidator
import com.cydoniancitizen.bingee.domain.background.BackgroundWorkScheduler
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MetadataBackfillSelectionAndPolicyTest {
    private val t0 = Instant.parse("2026-08-01T10:00:00Z")

    @Test
    fun fairBatchPrioritizesInLibraryWhileGuaranteeingOutOfLibraryProgressAgainstStarvation() {
        val inLib = (1..30).map { candidate(it.toLong(), "in-$it", inLibrary = true, attemptedAt = null) }
        val outLib = (101..110).map { candidate(it.toLong(), "out-$it", inLibrary = false, attemptedAt = null) }

        val batch = selectFairMetadataBackfillBatch(inLib, outLib, limit = 20)
        assertEquals(20, batch.size)
        // 80% priority to in-library (16 items), 20% anti-starvation quota to out-of-library (4 items).
        assertEquals((1..16).map { "in-$it" }, batch.take(16).map { it.externalId })
        assertEquals((101..104).map { "out-$it" }, batch.drop(16).map { it.externalId })

        // When no out-of-library items exist, in-library gets 100% of the batch.
        val allIn = selectFairMetadataBackfillBatch(inLib, emptyList(), limit = 20)
        assertEquals((1..20).map { "in-$it" }, allIn.map { it.externalId })

        // When only 2 in-library items exist, they still lead and out-of-library fills the rest.
        val mostlyOut = selectFairMetadataBackfillBatch(inLib.take(2), outLib, limit = 10)
        assertEquals(
            listOf("in-1", "in-2") + (101..108).map { "out-$it" },
            mostlyOut.map { it.externalId }
        )
    }

    @Test
    fun attemptedOrFailingInLibraryItemsNeverBlockUnattemptedOutOfLibraryItems() {
        val failingInLib = (1..5).map { candidate(it.toLong(), "fail-in-$it", inLibrary = true, attemptedAt = t0) }
        val unattemptedOut = (10..11).map {
            candidate(it.toLong(), "fresh-out-$it", inLibrary = false, attemptedAt = null)
        }

        val batch = selectFairMetadataBackfillBatch(failingInLib, unattemptedOut, limit = 3)
        assertEquals(listOf("fresh-out-10", "fresh-out-11", "fail-in-1"), batch.map { it.externalId })
    }

    @Test
    fun missingSeasonsOrderVerifiedRegularBeforeSpecialsBeforeOrphanedStubsAndSkipKnownEmpty() {
        val seriesRef = ExternalMediaRef(MediaSource.TMDB, "100")
        fun cached(number: Int, remoteId: String?, fetchedAt: Instant? = null, knownEmpty: Boolean = false) =
            CachedSeason(
                season = Season(
                    seriesRef = seriesRef,
                    externalRef = remoteId?.let { ExternalMediaRef(MediaSource.TMDB, it) },
                    seasonNumber = number,
                    episodeCount = if (knownEmpty) 0 else 5
                ),
                metadataUpdatedAt = t0,
                episodesFetchedAt = fetchedAt,
                episodes = emptyList(),
                progress = SeasonProgress.EMPTY,
                episodeCacheFreshness = null,
                isKnownEmpty = knownEmpty
            )

        val seasons = listOf(
            cached(number = 99, remoteId = null), // orphaned stub season
            cached(number = 0, remoteId = "s0"), // specials
            cached(number = 2, remoteId = "s2"), // regular missing
            cached(number = 1, remoteId = "s1", fetchedAt = t0), // already fetched, but incomplete
            cached(number = 3, remoteId = "s3", knownEmpty = true), // known empty
            cached(number = 4, remoteId = "s4") // regular missing
        )

        assertEquals(listOf(1, 2, 4, 0, 99), selectMissingBackfillSeasonNumbers(seasons, limit = 10))
        assertEquals(listOf(1, 2), selectMissingBackfillSeasonNumbers(seasons, limit = 2))
    }

    @Test
    fun configuringValidCredentialAutomaticallyTriggersBackfillResumption() = runTest {
        var stored: TmdbCredential? = null
        var remoteValid = false
        val backfillEnqueues = mutableListOf<Boolean>()

        val store = object : TmdbCredentialStore {
            override suspend fun read(): AppResult<TmdbCredential?> = AppResult.Success(stored)
            override suspend fun save(credential: TmdbCredential): AppResult<Unit> {
                stored = credential
                return AppResult.Success(Unit)
            }
            override suspend fun delete(): AppResult<Unit> {
                stored = null
                return AppResult.Success(Unit)
            }
        }
        val scheduler = object : BackgroundWorkScheduler {
            override fun ensureCalendarRefresh() = Unit
            override fun reconcileNotificationWork(enabled: Boolean) = Unit
            override fun enqueueImmediateNotificationEvaluation() = Unit
            override fun enqueueMetadataBackfill(initialDelay: Duration, replace: Boolean) {
                backfillEnqueues += replace
            }
        }
        val remoteValidator = object : TmdbCredentialRemoteValidator {
            override suspend fun validate(credential: TmdbCredential): AppResult<Unit> =
                if (remoteValid) AppResult.Success(Unit) else AppResult.Failure(AppError.Unauthorized)
        }
        val repository = DefaultTmdbCredentialRepository(
            store = store,
            validator = TmdbCredentialValidator(),
            remoteValidator = remoteValidator,
            backgroundWorkScheduler = scheduler
        )

        val validJwt = "eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiJ0ZXN0In0.signature_token_value_12345"
        // Rejected credential must not trigger backfill.
        assertEquals(AppResult.Failure(AppError.Unauthorized), repository.validateAndSave(validJwt))
        assertTrue(backfillEnqueues.isEmpty())

        // Valid credential triggers immediate replacement backfill enqueue.
        remoteValid = true
        assertEquals(AppResult.Success(Unit), repository.validateAndSave(validJwt))
        assertEquals(listOf(true), backfillEnqueues)
    }

    private fun candidate(id: Long, externalId: String, inLibrary: Boolean, attemptedAt: Instant?) =
        MetadataBackfillCandidateRow(
            localMediaId = id,
            source = MediaSource.TMDB,
            externalId = externalId,
            mediaType = MediaType.MOVIE,
            inLibrary = inLibrary,
            attemptedAt = attemptedAt
        )
}
