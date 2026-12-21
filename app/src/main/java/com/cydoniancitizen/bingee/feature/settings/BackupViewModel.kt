package com.cydoniancitizen.bingee.feature.settings

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cydoniancitizen.bingee.core.credential.TmdbCredentialStatus
import com.cydoniancitizen.bingee.data.background.canAttemptBackfill
import com.cydoniancitizen.bingee.data.importexport.BackupAcquireResult
import com.cydoniancitizen.bingee.data.importexport.BackupArchiveInspector
import com.cydoniancitizen.bingee.data.importexport.BackupDataStore
import com.cydoniancitizen.bingee.data.importexport.BackupExportFailure
import com.cydoniancitizen.bingee.data.importexport.BackupFailureKind
import com.cydoniancitizen.bingee.data.importexport.BackupFileGateway
import com.cydoniancitizen.bingee.data.importexport.BackupInspectResult
import com.cydoniancitizen.bingee.data.importexport.BackupPreview
import com.cydoniancitizen.bingee.data.importexport.BackupRestoreFailure
import com.cydoniancitizen.bingee.data.importexport.BackupV4Preview
import com.cydoniancitizen.bingee.data.importexport.LocalPersonalStateSnapshot
import com.cydoniancitizen.bingee.data.importexport.StagedBackupFile
import com.cydoniancitizen.bingee.data.importexport.ValidatedBackupPlan
import com.cydoniancitizen.bingee.data.importexport.isInsufficientStorageError
import com.cydoniancitizen.bingee.di.DefaultDispatcher
import com.cydoniancitizen.bingee.domain.background.BackgroundWorkScheduler
import com.cydoniancitizen.bingee.domain.calendar.CalendarDateSource
import com.cydoniancitizen.bingee.domain.repository.ReleaseNotificationPreferencesRepository
import com.cydoniancitizen.bingee.domain.repository.TmdbCredentialRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

internal enum class BackupOperation {
    IDLE,
    SAVING,
    SHARING,
    ACQUIRING,
    VALIDATING,
    PREVIEW_READY,
    RESTORING,
    SUCCESS,
    FAILURE,
    CANCELLED
}

internal enum class MetadataReconstructionPauseReason {
    OFFLINE,
    CREDENTIAL_REQUIRED
}

internal data class MetadataReconstructionUiState(
    val pendingTitleCount: Int = 0,
    val unavailableTitleCount: Int = 0,
    val pauseReason: MetadataReconstructionPauseReason? = null
) {
    val isVisible: Boolean
        get() = pendingTitleCount > 0 || unavailableTitleCount > 0
}

internal data class BackupUiState(
    val today: LocalDate = LocalDate.MIN,
    val operation: BackupOperation = BackupOperation.IDLE,
    val preview: BackupPreview? = null,
    val failure: BackupFailureKind? = null,
    val restoredWithBackgroundSync: Boolean = false,
    val reconstruction: MetadataReconstructionUiState = MetadataReconstructionUiState()
)

@HiltViewModel
internal class BackupViewModel private constructor(
    private val clock: Clock,
    private val dataStore: BackupDataStore,
    private val fileGateway: BackupFileGateway,
    private val preferencesRepository: ReleaseNotificationPreferencesRepository,
    private val scheduler: BackgroundWorkScheduler,
    private val dateSource: CalendarDateSource,
    private val validationDispatcher: CoroutineDispatcher,
    private val credentialRepository: TmdbCredentialRepository?,
    private val credentialStatusFlow: Flow<TmdbCredentialStatus>,
    private val onlineFlow: Flow<Boolean>
) : ViewModel() {
    @Inject
    constructor(
        clock: Clock,
        dataStore: BackupDataStore,
        fileGateway: BackupFileGateway,
        preferencesRepository: ReleaseNotificationPreferencesRepository,
        scheduler: BackgroundWorkScheduler,
        dateSource: CalendarDateSource,
        @DefaultDispatcher validationDispatcher: CoroutineDispatcher,
        credentialRepository: TmdbCredentialRepository,
        @ApplicationContext context: Context
    ) : this(
        clock = clock,
        dataStore = dataStore,
        fileGateway = fileGateway,
        preferencesRepository = preferencesRepository,
        scheduler = scheduler,
        dateSource = dateSource,
        validationDispatcher = validationDispatcher,
        credentialRepository = credentialRepository,
        credentialStatusFlow = credentialRepository.status,
        onlineFlow = observeNetworkConnected(context)
    )

    constructor(
        clock: Clock,
        dataStore: BackupDataStore,
        fileGateway: BackupFileGateway,
        preferencesRepository: ReleaseNotificationPreferencesRepository,
        scheduler: BackgroundWorkScheduler,
        dateSource: CalendarDateSource,
        validationDispatcher: CoroutineDispatcher,
        credentialStatusFlow: Flow<TmdbCredentialStatus> = flowOf(TmdbCredentialStatus.Valid),
        onlineFlow: Flow<Boolean> = flowOf(true)
    ) : this(
        clock = clock,
        dataStore = dataStore,
        fileGateway = fileGateway,
        preferencesRepository = preferencesRepository,
        scheduler = scheduler,
        dateSource = dateSource,
        validationDispatcher = validationDispatcher,
        credentialRepository = null,
        credentialStatusFlow = credentialStatusFlow,
        onlineFlow = onlineFlow
    )
    private sealed interface PendingRestore {
        val stagedFile: StagedBackupFile
        val localState: LocalPersonalStateSnapshot

        data class V4(
            override val stagedFile: StagedBackupFile,
            val preview: BackupV4Preview,
            override val localState: LocalPersonalStateSnapshot
        ) : PendingRestore

        data class Legacy(
            override val stagedFile: StagedBackupFile,
            val plan: ValidatedBackupPlan,
            override val localState: LocalPersonalStateSnapshot
        ) : PendingRestore
    }

    private val mutableUiState = MutableStateFlow(BackupUiState(today = dateSource.currentDate()))
    val uiState: StateFlow<BackupUiState> = mutableUiState.asStateFlow()
    private val operationLock = Mutex()
    private var pendingRestore: PendingRestore? = null
    private var activeImportJob: Job? = null

    init {
        viewModelScope.launch {
            dateSource.observeDate().collect { today ->
                mutableUiState.update { it.copy(today = today) }
            }
        }
        viewModelScope.launch {
            if (credentialRepository?.status?.value == TmdbCredentialStatus.Checking) {
                try {
                    credentialRepository.refreshLocalStatus()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                }
            }
            combine(
                dataStore.observeMetadataBackfillStatus().distinctUntilChanged(),
                credentialStatusFlow,
                onlineFlow.distinctUntilChanged()
            ) { statusRow, credentialStatus, isOnline ->
                val credentialBlocked = (
                    credentialStatus != TmdbCredentialStatus.Checking &&
                        !credentialStatus.canAttemptBackfill()
                    ) || (statusRow.unauthorizedCount > 0 && credentialStatus != TmdbCredentialStatus.Valid)
                val pauseReason = when {
                    statusRow.pendingCount <= 0 -> null
                    credentialBlocked -> MetadataReconstructionPauseReason.CREDENTIAL_REQUIRED
                    !isOnline -> MetadataReconstructionPauseReason.OFFLINE
                    else -> null
                }
                MetadataReconstructionUiState(
                    pendingTitleCount = statusRow.pendingCount,
                    unavailableTitleCount = statusRow.unavailableCount,
                    pauseReason = pauseReason
                )
            }
                .distinctUntilChanged()
                .collect { reconstruction ->
                    mutableUiState.update { it.copy(reconstruction = reconstruction) }
                }
        }
    }

    /** Exports uncompressed Backup JSON v4 via private temp file and streams it to the SAF target. */
    fun saveTo(uri: Uri) {
        if (!operationLock.tryLock()) return
        viewModelScope.launch {
            var tempFile: File? = null
            var unlocked = false
            fun releaseLock() {
                if (!unlocked) {
                    unlocked = true
                    operationLock.unlock()
                }
            }
            try {
                clearPendingRestore()
                mutableUiState.update {
                    it.copy(
                        operation = BackupOperation.SAVING,
                        preview = null,
                        failure = null,
                        restoredWithBackgroundSync = false
                    )
                }
                val exportedAt = clock.instant()
                tempFile = fileGateway.createExportTempFile { file ->
                    dataStore.exportV4ToFile(exportedAt, file)
                }
                val failure = fileGateway.writeFromFile(uri, tempFile)
                tempFile.delete()
                tempFile = null
                releaseLock()
                mutableUiState.update {
                    it.copy(
                        operation = if (failure == null) BackupOperation.SUCCESS else BackupOperation.FAILURE,
                        failure = failure
                    )
                }
            } catch (failure: BackupExportFailure) {
                tempFile?.delete()
                tempFile = null
                releaseLock()
                fail(failure.kind)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                tempFile?.delete()
                tempFile = null
                releaseLock()
                fail(
                    if (failure.isInsufficientStorageError()) {
                        BackupFailureKind.INSUFFICIENT_STORAGE
                    } else {
                        BackupFailureKind.WRITE_FAILED
                    }
                )
            } finally {
                tempFile?.delete()
                releaseLock()
            }
        }
    }

    /** Exports uncompressed Backup JSON v4 into the private share store and opens the share chooser. */
    fun share() {
        if (!operationLock.tryLock()) return
        viewModelScope.launch {
            var unlocked = false
            fun releaseLock() {
                if (!unlocked) {
                    unlocked = true
                    operationLock.unlock()
                }
            }
            try {
                clearPendingRestore()
                mutableUiState.update {
                    it.copy(
                        operation = BackupOperation.SHARING,
                        preview = null,
                        failure = null,
                        restoredWithBackgroundSync = false
                    )
                }
                val exportedAt = clock.instant()
                val shareFile = fileGateway.createShareFile { file ->
                    dataStore.exportV4ToFile(exportedAt, file)
                }
                val failure = fileGateway.shareFile(shareFile)
                releaseLock()
                mutableUiState.update {
                    it.copy(
                        operation = if (failure == null) BackupOperation.SUCCESS else BackupOperation.FAILURE,
                        failure = failure
                    )
                }
            } catch (failure: BackupExportFailure) {
                releaseLock()
                fail(failure.kind)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                releaseLock()
                fail(
                    if (failure.isInsufficientStorageError()) {
                        BackupFailureKind.INSUFFICIENT_STORAGE
                    } else {
                        BackupFailureKind.WRITE_FAILED
                    }
                )
            } finally {
                releaseLock()
            }
        }
    }

    /**
     * Acquires the selected SAF document once into a private staging file, validates v1/v2/v3/v4
     * off the main thread without writing to Room, and prepares a confirmation preview bound to
     * both the file's SHA-256 digest and the current local personal-data snapshot.
     */
    fun importFrom(uri: Uri) {
        if (!operationLock.tryLock()) return
        val job = viewModelScope.launch {
            var acquired: StagedBackupFile? = null
            var keptForPreview = false
            var unlocked = false
            fun releaseLock() {
                if (!unlocked) {
                    unlocked = true
                    activeImportJob = null
                    operationLock.unlock()
                }
            }
            try {
                clearPendingRestore()
                mutableUiState.update {
                    it.copy(
                        operation = BackupOperation.ACQUIRING,
                        preview = null,
                        failure = null,
                        restoredWithBackgroundSync = false
                    )
                }
                when (val acquireResult = fileGateway.acquireForRestore(uri)) {
                    is BackupAcquireResult.Failure -> {
                        releaseLock()
                        fail(acquireResult.kind)
                        return@launch
                    }
                    is BackupAcquireResult.Success -> {
                        acquired = acquireResult.staged
                    }
                }
                val staged = checkNotNull(acquired)
                mutableUiState.update { it.copy(operation = BackupOperation.VALIDATING) }
                val now = clock.instant()
                val today = now.atZone(ZoneId.systemDefault()).toLocalDate()
                val localState = dataStore.capturePersonalStateSnapshot()
                val currentLibraryCount = localState.fingerprint.libraryCount
                val inspected = withContext(validationDispatcher) {
                    BackupArchiveInspector.inspect(
                        file = staged.file,
                        today = today,
                        now = now,
                        currentLibraryCount = currentLibraryCount,
                        sourceSha256 = staged.sha256Hex,
                        sourceByteCount = staged.byteCount
                    )
                }
                when (inspected) {
                    is BackupInspectResult.Failure -> {
                        acquired.delete()
                        acquired = null
                        releaseLock()
                        fail(inspected.kind)
                    }
                    is BackupInspectResult.V4 -> {
                        pendingRestore = PendingRestore.V4(staged, inspected.preview, localState)
                        keptForPreview = true
                        releaseLock()
                        mutableUiState.update {
                            it.copy(
                                operation = BackupOperation.PREVIEW_READY,
                                preview = inspected.preview.toBackupPreview(
                                    sourceSha256 = staged.sha256Hex,
                                    sourceByteCount = staged.byteCount
                                ),
                                failure = null
                            )
                        }
                    }
                    is BackupInspectResult.Legacy -> {
                        pendingRestore = PendingRestore.Legacy(staged, inspected.plan, localState)
                        keptForPreview = true
                        releaseLock()
                        mutableUiState.update {
                            it.copy(
                                operation = BackupOperation.PREVIEW_READY,
                                preview = inspected.preview,
                                failure = null
                            )
                        }
                    }
                }
            } catch (cancellation: CancellationException) {
                if (!keptForPreview) {
                    acquired?.delete()
                    acquired = null
                }
                releaseLock()
                mutableUiState.update {
                    it.copy(operation = BackupOperation.CANCELLED, preview = null, failure = null)
                }
                throw cancellation
            } catch (failure: Exception) {
                if (!keptForPreview) {
                    acquired?.delete()
                    acquired = null
                }
                releaseLock()
                fail(
                    if (failure.isInsufficientStorageError()) {
                        BackupFailureKind.INSUFFICIENT_STORAGE
                    } else {
                        BackupFailureKind.UNREADABLE
                    }
                )
            } finally {
                if (!keptForPreview) acquired?.delete()
                releaseLock()
            }
        }
        activeImportJob = job
    }

    /** Cancels an active acquisition/validation or dismisses a ready preview without touching Room. */
    fun cancelPreview() {
        val current = mutableUiState.value.operation
        if (current == BackupOperation.ACQUIRING || current == BackupOperation.VALIDATING) {
            activeImportJob?.cancel()
            return
        }
        if (current == BackupOperation.PREVIEW_READY) {
            clearPendingRestore()
            mutableUiState.update {
                it.copy(operation = BackupOperation.CANCELLED, preview = null, failure = null)
            }
        }
    }

    /**
     * Atomically applies the validated restore. Never auto-retries on uncertain outcomes, preserves
     * app settings, and never misreports post-commit warnings as unchanged-database failures.
     */
    fun confirmRestore() {
        val pending = pendingRestore ?: return
        if (!operationLock.tryLock()) return
        // Detach immediately so a completed, failed, or uncertain restore cannot be re-triggered.
        pendingRestore = null
        viewModelScope.launch {
            var committed = false
            var unlocked = false
            fun releaseLock() {
                if (!unlocked) {
                    unlocked = true
                    operationLock.unlock()
                }
            }
            try {
                mutableUiState.update {
                    it.copy(
                        operation = BackupOperation.RESTORING,
                        failure = null,
                        restoredWithBackgroundSync = false
                    )
                }
                try {
                    scheduler.cancelTransientBackgroundWork()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    // Worker cancellation is best-effort; RestoreGeneration prevents stale writes.
                }
                when (pending) {
                    is PendingRestore.V4 -> dataStore.restoreV4(
                        stagedFile = pending.stagedFile,
                        preview = pending.preview,
                        expectedLocalState = pending.localState
                    )
                    is PendingRestore.Legacy -> dataStore.restore(
                        plan = pending.plan,
                        expectedLocalState = pending.localState,
                        stagedFile = pending.stagedFile
                    )
                }
                committed = true
                var warning = false
                try {
                    scheduler.reconcileNotificationWork(preferencesRepository.preferences.first().enabled)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    warning = true
                }
                try {
                    scheduler.enqueueMetadataBackfill(replace = true)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    warning = true
                }
                pending.stagedFile.delete()
                releaseLock()
                mutableUiState.update {
                    it.copy(
                        operation = BackupOperation.SUCCESS,
                        preview = null,
                        failure = if (warning) BackupFailureKind.SCHEDULING_WARNING else null,
                        restoredWithBackgroundSync = pending is PendingRestore.V4
                    )
                }
            } catch (cancellation: CancellationException) {
                pending.stagedFile.delete()
                releaseLock()
                if (!committed) {
                    mutableUiState.update {
                        it.copy(operation = BackupOperation.CANCELLED, preview = null, failure = null)
                    }
                }
                throw cancellation
            } catch (failure: BackupRestoreFailure) {
                pending.stagedFile.delete()
                releaseLock()
                fail(failure.kind)
            } catch (failure: Exception) {
                pending.stagedFile.delete()
                releaseLock()
                if (committed) {
                    mutableUiState.update {
                        it.copy(
                            operation = BackupOperation.SUCCESS,
                            preview = null,
                            failure = BackupFailureKind.SCHEDULING_WARNING,
                            restoredWithBackgroundSync = pending is PendingRestore.V4
                        )
                    }
                } else {
                    fail(
                        if (failure.isInsufficientStorageError()) {
                            BackupFailureKind.INSUFFICIENT_STORAGE
                        } else {
                            BackupFailureKind.TRANSACTION_FAILED
                        }
                    )
                }
            } finally {
                pending.stagedFile.delete()
                releaseLock()
            }
        }
    }

    fun dismissFeedback() {
        if (mutableUiState.value.operation == BackupOperation.PREVIEW_READY) return
        mutableUiState.update {
            it.copy(
                today = dateSource.currentDate(),
                operation = BackupOperation.IDLE,
                preview = null,
                failure = null,
                restoredWithBackgroundSync = false
            )
        }
    }

    override fun onCleared() {
        clearPendingRestore()
        super.onCleared()
    }

    private fun clearPendingRestore() {
        pendingRestore?.stagedFile?.delete()
        pendingRestore = null
    }

    private fun fail(kind: BackupFailureKind) {
        mutableUiState.update {
            it.copy(
                operation = BackupOperation.FAILURE,
                preview = null,
                failure = kind,
                restoredWithBackgroundSync = false
            )
        }
    }
}

private fun observeNetworkConnected(context: Context): Flow<Boolean> = callbackFlow {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    if (manager == null) {
        trySend(true)
        close()
        return@callbackFlow
    }
    fun currentConnected(): Boolean = try {
        val active = manager.activeNetwork
        val caps = active?.let(manager::getNetworkCapabilities)
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } catch (_: Exception) {
        true
    }
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            trySend(currentConnected())
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            trySend(currentConnected())
        }

        override fun onLost(network: Network) {
            trySend(currentConnected())
        }
    }
    try {
        manager.registerDefaultNetworkCallback(callback)
    } catch (_: Exception) {
        trySend(true)
        close()
        return@callbackFlow
    }
    awaitClose {
        try {
            manager.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
    }
}.onStart {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val initial = try {
        val caps = manager?.activeNetwork?.let(manager::getNetworkCapabilities)
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } catch (_: Exception) {
        true
    }
    emit(initial)
}
