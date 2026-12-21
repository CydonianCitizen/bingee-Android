package com.cydoniancitizen.bingee.data.calendar

import com.cydoniancitizen.bingee.core.model.ExternalMediaRef
import com.cydoniancitizen.bingee.core.model.ReleaseEvent
import com.cydoniancitizen.bingee.core.model.ReleaseSubjectIdentity
import com.cydoniancitizen.bingee.core.result.AppError
import com.cydoniancitizen.bingee.core.result.AppResult
import com.cydoniancitizen.bingee.data.catchPersistence
import com.cydoniancitizen.bingee.data.importexport.RestoreGeneration
import com.cydoniancitizen.bingee.data.library.local.CalendarRefreshStateEntity
import com.cydoniancitizen.bingee.data.library.local.ReleaseEventDao
import com.cydoniancitizen.bingee.data.library.local.ReleaseEventRow
import com.cydoniancitizen.bingee.data.persistenceRead
import com.cydoniancitizen.bingee.data.persistenceWrite
import com.cydoniancitizen.bingee.domain.repository.ReleaseCalendarRepository
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

@Singleton
internal class DefaultReleaseCalendarRepository @Inject constructor(
    private val dao: ReleaseEventDao,
    private val clock: Clock,
    private val restoreGeneration: RestoreGeneration = RestoreGeneration()
) : ReleaseCalendarRepository {
    override fun observeEvents(fromDate: LocalDate): Flow<AppResult<List<ReleaseEvent>>> =
        observeMappedEvents(fromDate, throughDate = null)

    override fun observeEvents(fromDate: LocalDate, throughDate: LocalDate): Flow<AppResult<List<ReleaseEvent>>> =
        observeMappedEvents(fromDate, throughDate)

    private fun observeMappedEvents(fromDate: LocalDate, throughDate: LocalDate?): Flow<AppResult<List<ReleaseEvent>>> =
        dao.observeActiveEvents(fromDate, throughDate)
            .map<List<ReleaseEventRow>, AppResult<List<ReleaseEvent>>> { rows ->
                val events = rows.map(ReleaseEventRow::toDomain)
                AppResult.Success(events)
            }
            .catchPersistence()

    override fun observeLastSuccessfulRefresh(): Flow<AppResult<Instant?>> = dao.observeLastSuccessfulRefresh()
        .map<Instant?, AppResult<Instant?>> { AppResult.Success(it) }
        .catchPersistence()

    override suspend fun getEvents(fromDate: LocalDate, throughDate: LocalDate): AppResult<List<ReleaseEvent>> =
        persistenceRead {
            dao.getActiveEventsBetween(fromDate, throughDate)
                .map(ReleaseEventRow::toDomain)
        }

    override suspend fun backfill(): AppResult<Unit> {
        val started = restoreGeneration.currentIdentity
        if (started.activeRestores > 0) return AppResult.Failure(AppError.LocalStorageFailure)
        return persistenceWrite {
            restoreGeneration.ensureSameGeneration(started)
            dao.backfill(clock.instant())
        }
    }

    override suspend fun markRefreshSuccessful(at: Instant): AppResult<Unit> {
        val started = restoreGeneration.currentIdentity
        if (started.activeRestores > 0) return AppResult.Failure(AppError.LocalStorageFailure)
        return persistenceWrite {
            restoreGeneration.ensureSameGeneration(started)
            dao.replaceRefreshState(CalendarRefreshStateEntity(lastSuccessfulRefreshAt = at))
        }
    }
}

private fun ReleaseEventRow.toDomain(): ReleaseEvent = ReleaseEvent(
    mediaRef = ExternalMediaRef(source, parentExternalId),
    subject = ReleaseSubjectIdentity(source, subjectType, subjectExternalId, eventType),
    mediaType = mediaType,
    eventDate = eventDate,
    title = mediaTitle,
    posterUrl = posterUrl,
    seasonNumber = seasonNumber,
    episodeNumber = episodeNumber,
    subjectTitle = subjectTitle
)
