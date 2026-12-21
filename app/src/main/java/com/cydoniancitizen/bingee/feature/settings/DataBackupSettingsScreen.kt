package com.cydoniancitizen.bingee.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cydoniancitizen.bingee.R
import com.cydoniancitizen.bingee.core.designsystem.theme.BingeeDimensions
import com.cydoniancitizen.bingee.data.importexport.BACKUP_MIME_TYPE
import com.cydoniancitizen.bingee.data.importexport.BACKUP_SCHEMA_VERSION_V4
import com.cydoniancitizen.bingee.data.importexport.BackupFailureKind

@Composable
internal fun DataBackupSettingsScreen(
    onBack: () -> Unit,
    onOpenTvTimeImport: () -> Unit,
    modifier: Modifier = Modifier,
    backupViewModel: BackupViewModel = hiltViewModel()
) {
    val backupState by backupViewModel.uiState.collectAsStateWithLifecycle()
    val createBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(BACKUP_MIME_TYPE)
    ) { uri -> uri?.let(backupViewModel::saveTo) }
    val openBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let(backupViewModel::importFrom) }

    DataBackupSettingsContent(
        backupState = backupState,
        onSaveBackup = {
            createBackupLauncher.launch("bingee-backup-${backupState.today}.json")
        },
        onShareBackup = backupViewModel::share,
        onRestoreBackup = { openBackupLauncher.launch(arrayOf(BACKUP_MIME_TYPE, "text/json", "text/plain")) },
        onConfirmRestore = backupViewModel::confirmRestore,
        onCancelRestore = backupViewModel::cancelPreview,
        onDismissBackupFeedback = backupViewModel::dismissFeedback,
        onOpenTvTimeImport = onOpenTvTimeImport,
        onBack = onBack,
        modifier = modifier
    )
}

@Composable
internal fun DataBackupSettingsContent(
    backupState: BackupUiState,
    onSaveBackup: () -> Unit,
    onShareBackup: () -> Unit,
    onRestoreBackup: () -> Unit,
    onConfirmRestore: () -> Unit,
    onCancelRestore: () -> Unit,
    onDismissBackupFeedback: () -> Unit,
    onOpenTvTimeImport: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    SettingsPage(
        title = stringResource(R.string.settings_backup_title),
        onBack = onBack,
        modifier = modifier
    ) {
        BackupSection(
            state = backupState,
            onSave = onSaveBackup,
            onShare = onShareBackup,
            onRestore = onRestoreBackup,
            onCancel = onCancelRestore,
            onDismiss = onDismissBackupFeedback
        )

        HorizontalDivider()

        TvTimeImportSection(onOpen = onOpenTvTimeImport)
    }

    val preview = backupState.preview
    if (backupState.operation == BackupOperation.PREVIEW_READY && preview != null) {
        AlertDialog(
            onDismissRequest = onCancelRestore,
            title = { Text(stringResource(R.string.backup_replace_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(BingeeDimensions.contentSpacing)
                ) {
                    Text(stringResource(R.string.backup_preview_exported_at, preview.exportedAt))
                    Text(
                        stringResource(
                            R.string.backup_preview_counts,
                            pluralStringResource(
                                R.plurals.backup_preview_title_count,
                                preview.mediaCount,
                                preview.mediaCount
                            ),
                            pluralStringResource(
                                R.plurals.backup_preview_movie_count,
                                preview.movieCount,
                                preview.movieCount
                            ),
                            pluralStringResource(
                                R.plurals.backup_preview_series_count,
                                preview.seriesCount,
                                preview.seriesCount
                            )
                        )
                    )
                    Text(
                        stringResource(
                            R.string.backup_preview_personal_vs_library,
                            preview.mediaCount,
                            preview.libraryCount
                        )
                    )
                    Text(
                        stringResource(
                            R.string.backup_preview_personal_counts,
                            preview.libraryCount,
                            preview.watchedMovieCount,
                            preview.watchedEpisodeCount,
                            preview.ratingCount
                        )
                    )
                    Text(
                        stringResource(
                            R.string.backup_preview_extended_counts,
                            preview.favoriteCount,
                            preview.completedSeriesCount,
                            preview.abandonedSeriesCount
                        )
                    )
                    Text(stringResource(R.string.backup_preview_current_library, preview.currentLibraryCount))
                    Text(stringResource(R.string.backup_replace_warning))
                    Text(stringResource(R.string.backup_preserved_warning))
                    if (preview.schemaVersion >= BACKUP_SCHEMA_VERSION_V4) {
                        Text(stringResource(R.string.backup_v4_metadata_notice))
                    } else {
                        Text(stringResource(R.string.backup_legacy_settings_ignored_notice))
                    }
                    Text(stringResource(R.string.backup_plaintext_warning))
                }
            },
            confirmButton = {
                TextButton(onClick = onConfirmRestore) {
                    Text(stringResource(R.string.backup_replace_local_data))
                }
            },
            dismissButton = {
                TextButton(onClick = onCancelRestore) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun BackupSection(
    state: BackupUiState,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onRestore: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    val canStart = state.operation == BackupOperation.IDLE ||
        state.operation == BackupOperation.SUCCESS ||
        state.operation == BackupOperation.FAILURE ||
        state.operation == BackupOperation.CANCELLED
    val isBusy = state.operation == BackupOperation.SAVING ||
        state.operation == BackupOperation.SHARING ||
        state.operation == BackupOperation.ACQUIRING ||
        state.operation == BackupOperation.VALIDATING ||
        state.operation == BackupOperation.RESTORING
    val canCancelBusy = state.operation == BackupOperation.ACQUIRING ||
        state.operation == BackupOperation.VALIDATING
    val busyLabel = state.operation.busyLabelRes()?.let { stringResource(it) }
        ?: stringResource(R.string.backup_operation_in_progress)

    Text(stringResource(R.string.settings_backup_description))
    Text(stringResource(R.string.backup_plaintext_warning), style = MaterialTheme.typography.bodySmall)
    Column(verticalArrangement = Arrangement.spacedBy(BingeeDimensions.elementSpacing)) {
        Button(onClick = onSave, enabled = canStart, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.backup_save))
        }
        Button(onClick = onShare, enabled = canStart, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.backup_share))
        }
    }
    Button(onClick = onRestore, enabled = canStart, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.backup_restore))
    }
    if (isBusy) {
        Text(
            text = busyLabel,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall
        )
        LinearProgressIndicator(
            modifier = Modifier
                .fillMaxWidth()
                .semantics {
                    stateDescription = busyLabel
                    liveRegion = LiveRegionMode.Polite
                }
        )
        if (canCancelBusy) {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
        }
    }
    state.failure?.let { failure ->
        Text(
            text = stringResource(failure.toStringRes()),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = if (failure == BackupFailureKind.SCHEDULING_WARNING) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.error
            }
        )
        if (state.operation == BackupOperation.FAILURE) {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_dismiss)) }
        }
    }
    if (state.operation == BackupOperation.CANCELLED) {
        Text(
            text = stringResource(R.string.backup_cancelled),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        )
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_dismiss)) }
    }
    if (state.operation == BackupOperation.SUCCESS && state.failure == null) {
        Text(
            text = stringResource(
                if (state.restoredWithBackgroundSync) {
                    R.string.backup_restore_v4_success
                } else {
                    R.string.backup_success
                }
            ),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        )
    }
    if (state.reconstruction.isVisible) {
        val pendingCount = state.reconstruction.pendingTitleCount
        if (pendingCount > 0) {
            val statusText = when (state.reconstruction.pauseReason) {
                MetadataReconstructionPauseReason.CREDENTIAL_REQUIRED ->
                    pluralStringResource(R.plurals.backup_reconstruction_paused_credential, pendingCount, pendingCount)
                MetadataReconstructionPauseReason.OFFLINE ->
                    pluralStringResource(R.plurals.backup_reconstruction_paused_offline, pendingCount, pendingCount)
                null ->
                    pluralStringResource(R.plurals.backup_reconstruction_active, pendingCount, pendingCount)
            }
            Text(
                text = statusText,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall
            )
        }
        val unavailableCount = state.reconstruction.unavailableTitleCount
        if (unavailableCount > 0) {
            Text(
                text = pluralStringResource(
                    R.plurals.backup_reconstruction_unavailable,
                    unavailableCount,
                    unavailableCount
                ),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun TvTimeImportSection(onOpen: () -> Unit) {
    Text(
        text = stringResource(R.string.tvtime_import_title),
        modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.headlineSmall
    )
    Text(stringResource(R.string.tvtime_import_experimental))
    Text(stringResource(R.string.tvtime_import_privacy), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.tvtime_import_limitations), style = MaterialTheme.typography.bodySmall)
    Button(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.tvtime_import_open_action))
    }
}

private fun BackupOperation.busyLabelRes(): Int? = when (this) {
    BackupOperation.SAVING -> R.string.backup_status_saving
    BackupOperation.SHARING -> R.string.backup_status_sharing
    BackupOperation.ACQUIRING -> R.string.backup_status_acquiring
    BackupOperation.VALIDATING -> R.string.backup_status_validating
    BackupOperation.RESTORING -> R.string.backup_status_restoring
    else -> null
}

private fun BackupFailureKind.toStringRes(): Int = when (this) {
    BackupFailureKind.UNREADABLE -> R.string.backup_error_unreadable
    BackupFailureKind.TOO_LARGE -> R.string.backup_error_too_large
    BackupFailureKind.INVALID_UTF8,
    BackupFailureKind.MALFORMED_JSON,
    BackupFailureKind.INVALID_STRUCTURE -> R.string.backup_error_malformed
    BackupFailureKind.WRONG_FORMAT -> R.string.backup_error_wrong_format
    BackupFailureKind.UNSUPPORTED_VERSION -> R.string.backup_error_unsupported_version
    BackupFailureKind.VALIDATION -> R.string.backup_error_validation
    BackupFailureKind.DUPLICATE_IDENTITY -> R.string.backup_error_duplicate
    BackupFailureKind.MISSING_REFERENCE -> R.string.backup_error_missing_reference
    BackupFailureKind.CONFLICTING_REFERENCE -> R.string.backup_error_conflicting_reference
    BackupFailureKind.WRITE_FAILED -> R.string.backup_error_write
    BackupFailureKind.EXPORT_TOO_LARGE -> R.string.backup_error_export_too_large
    BackupFailureKind.INSUFFICIENT_STORAGE -> R.string.backup_error_insufficient_storage
    BackupFailureKind.INTEGRITY_MISMATCH -> R.string.backup_error_integrity_mismatch
    BackupFailureKind.STALE_PREVIEW -> R.string.backup_error_stale_preview
    BackupFailureKind.COMMIT_UNCERTAIN -> R.string.backup_error_commit_uncertain
    BackupFailureKind.TRANSACTION_FAILED -> R.string.backup_error_transaction
    BackupFailureKind.SCHEDULING_WARNING -> R.string.backup_warning_schedule
}
