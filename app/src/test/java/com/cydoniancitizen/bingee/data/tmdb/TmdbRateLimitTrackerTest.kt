package com.cydoniancitizen.bingee.data.tmdb

import com.cydoniancitizen.bingee.core.credential.TmdbCredential
import com.cydoniancitizen.bingee.core.model.MediaType
import com.cydoniancitizen.bingee.core.result.AppError
import com.cydoniancitizen.bingee.core.result.AppResult
import com.cydoniancitizen.bingee.data.credential.TmdbCredentialStore
import com.cydoniancitizen.bingee.data.settings.AppLanguage
import com.cydoniancitizen.bingee.data.settings.AppTheme
import com.cydoniancitizen.bingee.data.settings.AppearancePreferences
import com.cydoniancitizen.bingee.data.tmdb.details.TmdbDetailsClient
import com.cydoniancitizen.bingee.data.tmdb.details.TmdbDetailsService
import com.cydoniancitizen.bingee.data.tmdb.series.TmdbSeasonClient
import com.cydoniancitizen.bingee.data.tmdb.series.TmdbSeasonService
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class TmdbRateLimitTrackerTest {
    private var now: Instant = Instant.parse("2026-10-21T07:28:00Z")
    private val clock = object : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = now
    }
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun honorsLongRetryAfterAcrossRestart() {
        val tracker = TmdbRateLimitTracker(clock)
        assertNull(tracker.currentDeadline())

        // Multi-hour Retry-After exceeding standard WorkManager backoff must be respected in full.
        val twoHours = tracker.recordRateLimited("7200")
        assertEquals(now.plusSeconds(7200), twoHours)
        assertEquals(Duration.ofHours(2), tracker.remainingDelay())

        // Shorter subsequent Retry-After never shrinks an active longer rate-limit window.
        assertEquals(now.plusSeconds(7200), tracker.recordRateLimited("15"))

        // Advance past window -> clears deadline.
        now = now.plusSeconds(7201)
        assertNull(tracker.currentDeadline())
        assertNull(tracker.remainingDelay())

        // RFC-1123 HTTP-date Retry-After header.
        val httpDateDeadline = tracker.recordRateLimited("Wed, 21 Oct 2026 10:00:00 GMT")
        assertEquals(Instant.parse("2026-10-21T10:00:00Z"), httpDateDeadline)

        // Missing or malformed Retry-After falls back to DEFAULT_RETRY_AFTER; long deadlines survive restart.
        now = Instant.parse("2026-10-21T11:00:00Z")
        assertEquals(now.plus(TmdbRateLimitTracker.DEFAULT_RETRY_AFTER), tracker.recordRateLimited(null))
        val file = java.io.File.createTempFile("tmdb", ".deadline")
        try {
            val persistent = TmdbRateLimitTracker(clock, file)
            assertEquals(now.plusSeconds(9999999), persistent.recordRateLimited("9999999"))
            assertEquals(now.plusSeconds(9999999), TmdbRateLimitTracker(clock, file).currentDeadline())
        } finally {
            file.delete()
        }
    }

    @Test
    fun detailsAndSeasonClientsCaptureRetryAfterAndMapHttpErrorCodesDeterministically() = runBlocking {
        val tracker = TmdbRateLimitTracker(clock)
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(OkHttpClient.Builder().build())
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val credentialStore = object : TmdbCredentialStore {
            override suspend fun read(): AppResult<TmdbCredential?> =
                AppResult.Success(TmdbCredential("eyJhbGciOiJIUzI1NiJ9.test.signature"))
            override suspend fun save(credential: TmdbCredential): AppResult<Unit> = AppResult.Success(Unit)
            override suspend fun delete(): AppResult<Unit> = AppResult.Success(Unit)
        }
        val appearance = object : AppearancePreferences {
            override fun observeTheme(): Flow<AppTheme> = flowOf(AppTheme.SYSTEM_DEFAULT)
            override suspend fun setTheme(theme: AppTheme) = Unit
            override fun observeLanguage(): Flow<AppLanguage> = flowOf(AppLanguage.ENGLISH)
            override suspend fun setLanguage(language: AppLanguage) = Unit
            override suspend fun getEffectiveTmdbLanguage(): String = "en-US"
        }
        val detailsClient = TmdbDetailsClient(
            credentialStore,
            retrofit.create(TmdbDetailsService::class.java),
            appearance,
            tracker
        )
        val seasonClient = TmdbSeasonClient(
            credentialStore,
            retrofit.create(TmdbSeasonService::class.java),
            appearance,
            tracker
        )

        // 429 with Retry-After seconds
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "180"))
        assertEquals(AppResult.Failure(AppError.RateLimited), detailsClient.load(550L, MediaType.MOVIE))
        assertEquals(Duration.ofSeconds(180), tracker.remainingDelay())

        assertEquals(AppResult.Failure(AppError.RateLimited), seasonClient.load(100L, 1))
        assertEquals(1, server.requestCount)
        now = now.plusSeconds(180)

        // 401 & 403 -> Unauthorized
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(AppResult.Failure(AppError.Unauthorized), detailsClient.load(550L, MediaType.MOVIE))
        server.enqueue(MockResponse().setResponseCode(403))
        assertEquals(AppResult.Failure(AppError.Unauthorized), seasonClient.load(100L, 1))

        // 404 -> MissingData
        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals(AppResult.Failure(AppError.MissingData), detailsClient.load(9999L, MediaType.SERIES))

        // 503 -> RemoteServiceFailure
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(AppResult.Failure(AppError.RemoteServiceFailure), seasonClient.load(100L, 1))

        // Incomplete / invalid payload -> InvalidRemoteResponse
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id": 550, "title": "   "}"""))
        assertEquals(AppResult.Failure(AppError.InvalidRemoteResponse), detailsClient.load(550L, MediaType.MOVIE))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{malformed-json"))
        assertEquals(AppResult.Failure(AppError.InvalidRemoteResponse), seasonClient.load(100L, 1))
    }
}
