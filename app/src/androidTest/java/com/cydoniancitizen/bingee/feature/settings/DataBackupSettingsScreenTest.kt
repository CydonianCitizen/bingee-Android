package com.cydoniancitizen.bingee.feature.settings

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.cydoniancitizen.bingee.R
import com.cydoniancitizen.bingee.core.designsystem.theme.BingeeTheme
import com.cydoniancitizen.bingee.data.importexport.BackupPreview
import com.cydoniancitizen.bingee.testutil.TestLocaleRule
import com.cydoniancitizen.bingee.testutil.localizedTestContext
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DataBackupSettingsScreenTest {
    @get:Rule(order = 0)
    val localeRule = TestLocaleRule()

    private val context get() = localizedTestContext

    @get:Rule(order = 1)
    val composeRule = createComposeRule()

    @Test
    fun backupActionsAndTvTimeImportAreReachable() {
        val tvTimeOpened = AtomicBoolean(false)

        composeRule.setContent {
            BingeeTheme {
                DataBackupSettingsContent(
                    backupState = BackupUiState(),
                    onSaveBackup = {},
                    onShareBackup = {},
                    onRestoreBackup = {},
                    onConfirmRestore = {},
                    onCancelRestore = {},
                    onDismissBackupFeedback = {},
                    onOpenTvTimeImport = { tvTimeOpened.set(true) },
                    onBack = {}
                )
            }
        }

        composeRule.onNodeWithText(context.getString(R.string.settings_backup_title)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.backup_save)).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.backup_share)).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.backup_restore)).performScrollTo().assertIsDisplayed()
        composeRule.onNode(hasText(context.getString(R.string.tvtime_import_open_action)) and hasClickAction())
            .performScrollTo()
            .assertIsDisplayed()

        composeRule.onNode(
            hasText(context.getString(R.string.tvtime_import_open_action)) and hasClickAction()
        ).performClick()
        assertTrue(tvTimeOpened.get())
    }

    @Test
    fun restorePreviewUsesLocalizedTitleMovieAndSeriesCounts() {
        fun preview(mediaCount: Int, movieCount: Int, seriesCount: Int) = BackupPreview(
            schemaVersion = 3,
            exportedAt = "2026-11-30T12:00:00Z",
            mediaCount = mediaCount,
            movieCount = movieCount,
            seriesCount = seriesCount,
            libraryCount = 0,
            watchedMovieCount = 0,
            watchedEpisodeCount = 0,
            ratingCount = 0,
            currentLibraryCount = 0,
            notificationLeadDays = 0,
            notifyMovieReleases = false,
            notifySeasonPremieres = false,
            notifyEpisodeAirings = false
        )

        val previewState = mutableStateOf(preview(0, 0, 0))
        composeRule.setContent {
            BingeeTheme {
                DataBackupSettingsContent(
                    backupState = BackupUiState(
                        operation = BackupOperation.PREVIEW_READY,
                        preview = previewState.value
                    ),
                    onSaveBackup = {},
                    onShareBackup = {},
                    onRestoreBackup = {},
                    onConfirmRestore = {},
                    onCancelRestore = {},
                    onDismissBackupFeedback = {},
                    onOpenTvTimeImport = {},
                    onBack = {}
                )
            }
        }

        val english = context.resources.configuration.locales[0].language == "en"
        val cases = listOf(
            Triple(0, 0, 0) to if (english) {
                "Incoming: 0 titles (0 movies, 0 series)."
            } else {
                "In arrivo: 0 titoli (0 film, 0 serie)."
            },
            Triple(1, 1, 0) to if (english) {
                "Incoming: 1 title (1 movie, 0 series)."
            } else {
                "In arrivo: 1 titolo (1 film, 0 serie)."
            },
            Triple(1, 0, 1) to if (english) {
                "Incoming: 1 title (0 movies, 1 series)."
            } else {
                "In arrivo: 1 titolo (0 film, 1 serie)."
            },
            Triple(2, 2, 0) to if (english) {
                "Incoming: 2 titles (2 movies, 0 series)."
            } else {
                "In arrivo: 2 titoli (2 film, 0 serie)."
            },
            Triple(2, 0, 2) to if (english) {
                "Incoming: 2 titles (0 movies, 2 series)."
            } else {
                "In arrivo: 2 titoli (0 film, 2 serie)."
            },
            Triple(2, 1, 1) to if (english) {
                "Incoming: 2 titles (1 movie, 1 series)."
            } else {
                "In arrivo: 2 titoli (1 film, 1 serie)."
            }
        )

        cases.forEach { (counts, expectedText) ->
            composeRule.runOnIdle {
                previewState.value = preview(counts.first, counts.second, counts.third)
            }
            composeRule.onNodeWithText(expectedText).assertIsDisplayed()
        }
    }

    @Test
    fun v4RestorePreviewShowsAllPersonalCountsSettingsPreservationAndMetadataNotice() {
        val v4Preview = BackupPreview(
            schemaVersion = 4,
            exportedAt = "2026-08-04T10:00:00Z",
            mediaCount = 12,
            movieCount = 7,
            seriesCount = 5,
            libraryCount = 9,
            watchedMovieCount = 4,
            watchedEpisodeCount = 85,
            ratingCount = 6,
            currentLibraryCount = 3,
            favoriteCount = 5,
            completedSeriesCount = 2,
            abandonedSeriesCount = 1
        )
        composeRule.setContent {
            BingeeTheme {
                DataBackupSettingsContent(
                    backupState = BackupUiState(
                        operation = BackupOperation.PREVIEW_READY,
                        preview = v4Preview
                    ),
                    onSaveBackup = {},
                    onShareBackup = {},
                    onRestoreBackup = {},
                    onConfirmRestore = {},
                    onCancelRestore = {},
                    onDismissBackupFeedback = {},
                    onOpenTvTimeImport = {},
                    onBack = {}
                )
            }
        }

        composeRule.onNodeWithText(
            context.getString(R.string.backup_preview_exported_at, "2026-08-04T10:00:00Z")
        ).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(
            context.getString(R.string.backup_preview_personal_vs_library, 12, 9)
        ).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(
            context.getString(R.string.backup_preview_extended_counts, 5, 2, 1)
        ).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(
            context.getString(R.string.backup_preserved_warning)
        ).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(
            context.getString(R.string.backup_v4_metadata_notice)
        ).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun backupStatesDistinguishAcquiringValidatingApplyingAndCancelled() {
        val operationState = mutableStateOf(BackupOperation.ACQUIRING)
        composeRule.setContent {
            BingeeTheme {
                DataBackupSettingsContent(
                    backupState = BackupUiState(operation = operationState.value),
                    onSaveBackup = {},
                    onShareBackup = {},
                    onRestoreBackup = {},
                    onConfirmRestore = {},
                    onCancelRestore = {},
                    onDismissBackupFeedback = {},
                    onOpenTvTimeImport = {},
                    onBack = {}
                )
            }
        }

        composeRule.onNodeWithText(context.getString(R.string.backup_status_acquiring))
            .performScrollTo().assertIsDisplayed()

        composeRule.runOnIdle { operationState.value = BackupOperation.VALIDATING }
        composeRule.onNodeWithText(context.getString(R.string.backup_status_validating))
            .performScrollTo().assertIsDisplayed()

        composeRule.runOnIdle { operationState.value = BackupOperation.RESTORING }
        composeRule.onNodeWithText(context.getString(R.string.backup_status_restoring))
            .performScrollTo().assertIsDisplayed()

        composeRule.runOnIdle { operationState.value = BackupOperation.CANCELLED }
        composeRule.onNodeWithText(context.getString(R.string.backup_cancelled))
            .performScrollTo().assertIsDisplayed()
    }

    @Test
    fun v4PostRestoreNoticeAndDiscreetReconstructionIndicatorHandleActiveOfflineCredentialAndUnavailableStates() {
        val uiState = mutableStateOf(
            BackupUiState(
                operation = BackupOperation.SUCCESS,
                restoredWithBackgroundSync = true,
                reconstruction = MetadataReconstructionUiState(
                    pendingTitleCount = 5,
                    unavailableTitleCount = 0,
                    pauseReason = null
                )
            )
        )

        composeRule.setContent {
            BingeeTheme {
                DataBackupSettingsContent(
                    backupState = uiState.value,
                    onSaveBackup = {},
                    onShareBackup = {},
                    onRestoreBackup = {},
                    onConfirmRestore = {},
                    onCancelRestore = {},
                    onDismissBackupFeedback = {},
                    onOpenTvTimeImport = {},
                    onBack = {}
                )
            }
        }

        composeRule.onNodeWithText(context.getString(R.string.backup_restore_v4_success))
            .performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(
            context.resources.getQuantityString(R.plurals.backup_reconstruction_active, 5, 5)
        ).performScrollTo().assertIsDisplayed()

        // Offline state
        composeRule.runOnIdle {
            uiState.value = uiState.value.copy(
                reconstruction = MetadataReconstructionUiState(
                    pendingTitleCount = 3,
                    pauseReason = MetadataReconstructionPauseReason.OFFLINE
                )
            )
        }
        composeRule.onNodeWithText(
            context.resources.getQuantityString(R.plurals.backup_reconstruction_paused_offline, 3, 3)
        ).performScrollTo().assertIsDisplayed()

        // Credential missing/invalid state
        composeRule.runOnIdle {
            uiState.value = uiState.value.copy(
                reconstruction = MetadataReconstructionUiState(
                    pendingTitleCount = 1,
                    pauseReason = MetadataReconstructionPauseReason.CREDENTIAL_REQUIRED
                )
            )
        }
        composeRule.onNodeWithText(
            context.resources.getQuantityString(R.plurals.backup_reconstruction_paused_credential, 1, 1)
        ).performScrollTo().assertIsDisplayed()

        // Unavailable titles preserved state
        composeRule.runOnIdle {
            uiState.value = uiState.value.copy(
                operation = BackupOperation.IDLE,
                restoredWithBackgroundSync = false,
                reconstruction = MetadataReconstructionUiState(
                    pendingTitleCount = 0,
                    unavailableTitleCount = 2
                )
            )
        }
        composeRule.onNodeWithText(
            context.resources.getQuantityString(R.plurals.backup_reconstruction_unavailable, 2, 2)
        ).performScrollTo().assertIsDisplayed()
    }
}
