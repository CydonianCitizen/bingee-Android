package com.cydoniancitizen.bingee.data

import android.database.sqlite.SQLiteException
import com.cydoniancitizen.bingee.core.result.AppError
import com.cydoniancitizen.bingee.core.result.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

/** Maps a failure from a local Room write or read to the error the UI reports. */
internal fun Throwable.toPersistenceError(): AppError = when (this) {
    is IllegalArgumentException,
    is IllegalStateException -> AppError.CorruptedData
    is SQLiteException -> AppError.LocalStorageFailure
    else -> AppError.Unknown
}

internal suspend inline fun <T> persistenceRead(block: () -> T): AppResult<T> = try {
    AppResult.Success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (throwable: Throwable) {
    AppResult.Failure(throwable.toPersistenceError())
}

internal suspend inline fun persistenceWrite(block: () -> Unit): AppResult<Unit> = persistenceRead(block)

internal fun <T> Flow<AppResult<T>>.catchPersistence(): Flow<AppResult<T>> = catch { throwable ->
    if (throwable is CancellationException) throw throwable
    emit(AppResult.Failure(throwable.toPersistenceError()))
}

internal fun <T, R> Flow<T>.asPersistenceResult(transform: (T) -> R): Flow<AppResult<R>> =
    map { value -> persistenceRead { transform(value) } }.catchPersistence()
