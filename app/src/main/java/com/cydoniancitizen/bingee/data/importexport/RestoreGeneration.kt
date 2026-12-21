package com.cydoniancitizen.bingee.data.importexport

import com.cydoniancitizen.bingee.core.result.AppError
import com.cydoniancitizen.bingee.core.result.AppResult
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Thrown when an async operation from a previous database generation attempts to commit after a
 * backup restore started or completed.
 */
internal class StaleRestoreGenerationException :
    RuntimeException("Database generation changed while operation was in flight")

/** Transient identity boundary: restored local IDs can name different works. Never exported. */
@Singleton
internal class RestoreGeneration @Inject constructor() {
    val restoreMutex = Mutex()

    suspend inline fun <T> personalWrite(block: () -> AppResult<T>): AppResult<T> {
        val started = currentIdentity
        if (started.activeRestores != 0) return AppResult.Failure(AppError.LocalStorageFailure)
        return restoreMutex.withLock {
            if (!isSameGeneration(started)) return@withLock AppResult.Failure(AppError.LocalStorageFailure)
            try {
                block()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                // Cancellation can arrive after SQLite committed but before the DAO returned.
                recordPersonalMutation()
                throw cancelled
            }
        }
    }

    private val generation = MutableStateFlow(RestoreIdentity())
    private val personalMutations = AtomicLong(0L)

    val changes = generation.asStateFlow()

    val currentIdentity: RestoreIdentity
        get() = generation.value

    val personalMutationVersion: Long
        get() = personalMutations.get()

    fun isRestoreActive(): Boolean = generation.value.activeRestores > 0

    fun isSameGeneration(snapshot: RestoreIdentity): Boolean {
        val current = generation.value
        return current.activeRestores == 0 &&
            snapshot.activeRestores == 0 &&
            current.generation == snapshot.generation
    }

    fun ensureSameGeneration(snapshot: RestoreIdentity) {
        if (!isSameGeneration(snapshot)) {
            throw StaleRestoreGenerationException()
        }
    }

    fun ensureNoActiveRestore() {
        if (isRestoreActive()) {
            throw StaleRestoreGenerationException()
        }
    }

    fun recordPersonalMutation() {
        personalMutations.incrementAndGet()
    }

    fun beginRestore(): RestoreIdentity {
        var updated = generation.value
        generation.update { current ->
            current.copy(generation = current.generation + 1, activeRestores = current.activeRestores + 1).also {
                updated = it
            }
        }
        return updated
    }

    fun endRestore() {
        generation.update { it.copy(generation = it.generation + 1, activeRestores = it.activeRestores - 1) }
    }
}

internal data class RestoreIdentity(val generation: Long = 0, val activeRestores: Int = 0)
