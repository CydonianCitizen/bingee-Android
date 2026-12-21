package com.cydoniancitizen.bingee.data.credential

import com.cydoniancitizen.bingee.core.credential.TmdbCredential
import com.cydoniancitizen.bingee.core.credential.TmdbCredentialStatus
import com.cydoniancitizen.bingee.core.credential.TmdbCredentialValidation
import com.cydoniancitizen.bingee.core.credential.TmdbCredentialValidator
import com.cydoniancitizen.bingee.core.result.AppError
import com.cydoniancitizen.bingee.core.result.AppResult
import com.cydoniancitizen.bingee.data.tmdb.auth.TmdbCredentialRemoteValidator
import com.cydoniancitizen.bingee.domain.background.BackgroundWorkScheduler
import com.cydoniancitizen.bingee.domain.repository.TmdbCredentialRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Singleton
internal class DefaultTmdbCredentialRepository @Inject constructor(
    private val store: TmdbCredentialStore,
    private val validator: TmdbCredentialValidator,
    private val remoteValidator: TmdbCredentialRemoteValidator,
    private val backgroundWorkScheduler: BackgroundWorkScheduler
) : TmdbCredentialRepository {
    constructor(
        store: TmdbCredentialStore,
        validator: TmdbCredentialValidator,
        remoteValidator: TmdbCredentialRemoteValidator
    ) : this(store, validator, remoteValidator, NoOpCredentialBackgroundWorkScheduler)
    private val commitMutex = Mutex()
    private val stateLock = Any()
    private val mutableStatus = MutableStateFlow<TmdbCredentialStatus>(TmdbCredentialStatus.Checking)
    private var generation = 0L
    private var fallbackStatus: TmdbCredentialStatus = TmdbCredentialStatus.NotConfigured
    private var hasStoredCredential = false

    override val status: StateFlow<TmdbCredentialStatus> = mutableStatus.asStateFlow()

    override suspend fun refreshLocalStatus() = commitMutex.withLock {
        val observedGeneration = synchronized(stateLock) {
            if (mutableStatus.value is TmdbCredentialStatus.Validating) return@withLock
            generation
        }
        // Read under the commit lock so a half-finished save or rollback is never reported.
        val stored = store.read()
        synchronized(stateLock) {
            if (generation != observedGeneration) return@withLock
            when (stored) {
                is AppResult.Success -> {
                    hasStoredCredential = stored.value != null
                    setStableStatus(
                        if (hasStoredCredential) TmdbCredentialStatus.Valid else TmdbCredentialStatus.NotConfigured
                    )
                }

                is AppResult.Failure -> setStableStatus(TmdbCredentialStatus.StorageUnreadable)
            }
        }
    }

    override suspend fun validateAndSave(input: String): AppResult<Unit> =
        when (val local = validator.validate(input)) {
            is TmdbCredentialValidation.Invalid -> AppResult.Failure(AppError.InvalidInput)
            is TmdbCredentialValidation.Valid -> validateAndSave(local.credential)
        }

    override suspend fun revalidateStored(): AppResult<Unit> = validateAndSave(null)

    override suspend fun remove(): AppResult<Unit> {
        // A removal outranks every earlier save: the new generation makes an in-flight commit roll back,
        // and the commit lock runs this delete after that rollback, so the removed secret never returns.
        cancelValidation()
        return commitMutex.withLock {
            val result = store.delete()
            synchronized(stateLock) {
                when (result) {
                    is AppResult.Success -> {
                        hasStoredCredential = false
                        setStableStatus(TmdbCredentialStatus.NotConfigured)
                    }

                    is AppResult.Failure -> setStableStatus(TmdbCredentialStatus.StorageUnreadable)
                }
            }
            result
        }
    }

    override fun cancelValidation() {
        synchronized(stateLock) {
            generation++
            if (mutableStatus.value is TmdbCredentialStatus.Validating) {
                mutableStatus.value = fallbackStatus
            }
        }
    }

    private suspend fun validateAndSave(credential: TmdbCredential?): AppResult<Unit> {
        val requestGeneration = synchronized(stateLock) { ++generation }
        try {
            val (candidate, previousCredential) = commitMutex.withLock {
                val stored = store.read()
                synchronized(stateLock) {
                    ensureCurrent(requestGeneration)
                    val previous = when (stored) {
                        is AppResult.Success -> stored.value
                        is AppResult.Failure -> {
                            // An explicit replacement can recover an unreadable store with no known backup token.
                            if (credential == null) {
                                setStableStatus(TmdbCredentialStatus.StorageUnreadable)
                                return stored
                            }
                            fallbackStatus = TmdbCredentialStatus.StorageUnreadable
                            null
                        }
                    }
                    hasStoredCredential = previous != null
                    if (hasStoredCredential && fallbackStatus !is TmdbCredentialStatus.Valid &&
                        fallbackStatus !is TmdbCredentialStatus.Rejected &&
                        fallbackStatus !is TmdbCredentialStatus.TemporarilyUnverifiable
                    ) {
                        fallbackStatus = TmdbCredentialStatus.Valid
                    }
                    val candidate = credential ?: previous
                    if (candidate == null) {
                        setStableStatus(TmdbCredentialStatus.NotConfigured)
                        return AppResult.Failure(AppError.MissingData)
                    }
                    if (credential == null &&
                        validator.validate(candidate.reveal()) is TmdbCredentialValidation.Invalid
                    ) {
                        setStableStatus(TmdbCredentialStatus.StorageUnreadable)
                        return AppResult.Failure(AppError.CorruptedData)
                    }
                    mutableStatus.value = TmdbCredentialStatus.Validating(hasStoredCredential)
                    candidate to previous
                }
            }

            return when (val remoteResult = remoteValidator.validate(candidate)) {
                is AppResult.Success ->
                    saveCurrent(requestGeneration, candidate, previousCredential)

                is AppResult.Failure -> synchronized(stateLock) {
                    ensureCurrent(requestGeneration)
                    val nextStatus =
                        if (remoteResult.error == AppError.Unauthorized) {
                            TmdbCredentialStatus.Rejected(hasStoredCredential)
                        } else {
                            TmdbCredentialStatus.TemporarilyUnverifiable(
                                error = remoteResult.error,
                                hasStoredCredential = hasStoredCredential
                            )
                        }
                    setStableStatus(nextStatus)
                    remoteResult
                }
            }
        } finally {
            // Back cancels the ViewModel's job without calling cancelValidation(). Only this
            // generation may release its loading state; a newer validation or removal owns its own.
            synchronized(stateLock) {
                if (generation == requestGeneration && mutableStatus.value is TmdbCredentialStatus.Validating) {
                    mutableStatus.value = fallbackStatus
                }
            }
        }
    }

    private suspend fun saveCurrent(
        requestGeneration: Long,
        credential: TmdbCredential,
        previousCredential: TmdbCredential?
    ): AppResult<Unit> = commitMutex.withLock {
        synchronized(stateLock) { ensureCurrent(requestGeneration) }
        val saved = try {
            store.save(credential)
        } catch (cancelled: CancellationException) {
            // IO may have committed before cancellation is delivered. Finish rollback while the
            // commit lock still excludes a newer save or removal, even though the caller is gone.
            val restored = withContext(NonCancellable) { rollback(previousCredential) }
            synchronized(stateLock) {
                if (restored is AppResult.Failure && generation == requestGeneration) {
                    setStableStatus(TmdbCredentialStatus.StorageUnreadable)
                }
            }
            throw cancelled
        }
        var becameValid = false
        val outcome = synchronized(stateLock) {
            if (generation == requestGeneration) {
                when (saved) {
                    is AppResult.Success -> {
                        hasStoredCredential = true
                        setStableStatus(TmdbCredentialStatus.Valid)
                        becameValid = true
                    }

                    is AppResult.Failure -> setStableStatus(TmdbCredentialStatus.StorageUnreadable)
                }
                saved
            } else {
                null
            }
        }
        if (outcome != null) {
            if (becameValid) {
                try {
                    backgroundWorkScheduler.enqueueMetadataBackfill(replace = true)
                } catch (_: Exception) {
                }
            }
            return@withLock outcome
        }
        val restored = withContext(NonCancellable) { rollback(previousCredential) }
        if (restored is AppResult.Failure) return@withLock restored
        throw CancellationException("Credential validation superseded")
    }

    private suspend fun rollback(previousCredential: TmdbCredential?): AppResult<Unit> =
        if (previousCredential == null) store.delete() else store.save(previousCredential)

    private fun ensureCurrent(requestGeneration: Long) {
        if (generation != requestGeneration) throw CancellationException("Credential validation superseded")
    }

    private fun setStableStatus(status: TmdbCredentialStatus) {
        fallbackStatus = status
        mutableStatus.value = status
    }
}

private object NoOpCredentialBackgroundWorkScheduler : BackgroundWorkScheduler {
    override fun ensureCalendarRefresh() = Unit
    override fun reconcileNotificationWork(enabled: Boolean) = Unit
    override fun enqueueImmediateNotificationEvaluation() = Unit
}
