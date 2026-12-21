package com.cydoniancitizen.bingee.feature.credential

import android.graphics.Bitmap
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import com.cydoniancitizen.bingee.R
import com.cydoniancitizen.bingee.core.credential.TmdbCredentialInputStatus
import com.cydoniancitizen.bingee.core.credential.TmdbCredentialStatus
import com.cydoniancitizen.bingee.core.designsystem.theme.BingeeTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class CredentialCaptureProtectionTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun editorBlocksScreenshotsResetsRevealOnReturnAndRestoresCapturesOnExit() {
        val editorVisible = mutableStateOf(false)
        val scenario = composeRule.activityRule.scenario
        val show = composeRule.activity.getString(R.string.credential_show)
        val hide = composeRule.activity.getString(R.string.credential_hide)
        showContent(editorVisible)
        assertScreenshotContainsWindow(expected = true)

        composeRule.runOnIdle { editorVisible.value = true }
        val field = composeRule.onNode(hasSetTextAction())
        field.performTextInput(FAKE_TOKEN)
        composeRule.onNodeWithText(show).performClick()
        composeRule.onNodeWithText(hide).assertIsDisplayed()
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(FAKE_TOKEN)))
        assertScreenshotContainsWindow(expected = false)
        assertWindowSecure(expected = true)

        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.onNodeWithText(show).assertIsDisplayed()
        val maskedToken = AnnotatedString("•".repeat(FAKE_TOKEN.length))
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, maskedToken))
        assertWindowSecure(expected = true)
        assertScreenshotContainsWindow(expected = false)

        composeRule.onNodeWithText(show).performClick()
        composeRule.onNodeWithText(hide).assertIsDisplayed()
        composeRule.runOnIdle { editorVisible.value = false }
        assertWindowSecure(expected = false)
        assertScreenshotContainsWindow(expected = true)
    }

    @Test
    fun editorExitPreservesAnAlreadySecureWindow() {
        val editorVisible = mutableStateOf(true)
        composeRule.activityRule.scenario.onActivity { it.window.addFlags(FLAG_SECURE) }
        showContent(editorVisible)
        assertWindowSecure(expected = true)

        composeRule.runOnIdle { editorVisible.value = false }
        assertWindowSecure(expected = true)
    }

    private fun showContent(editorVisible: State<Boolean>) {
        composeRule.setContent {
            BingeeTheme {
                Box(Modifier.fillMaxSize().background(Color(WINDOW_MARKER))) {
                    if (editorVisible.value) {
                        CredentialEditor(
                            titleRes = R.string.settings_tmdb_title,
                            descriptionRes = R.string.settings_tmdb_description,
                            credentialStatus = TmdbCredentialStatus.NotConfigured,
                            inputStatus = TmdbCredentialInputStatus.LOCALLY_VALID,
                            error = null,
                            onInputChanged = {},
                            onSubmit = {},
                            onRetry = {}
                        )
                    }
                }
            }
        }
    }

    private fun assertWindowSecure(expected: Boolean) {
        composeRule.waitForIdle()
        composeRule.activityRule.scenario.onActivity { activity ->
            assertEquals(expected, (activity.window.attributes.flags and FLAG_SECURE) != 0)
        }
    }

    private fun assertScreenshotContainsWindow(expected: Boolean) {
        composeRule.waitForIdle()
        // Android may return no screenshot or an image with the protected surface omitted.
        composeRule.waitUntil(timeoutMillis = 5_000) { screenshotContainsWindowMarker() == expected }
    }

    private fun screenshotContainsWindowMarker(): Boolean {
        val screenshot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return false
        val pixels = if (screenshot.config == Bitmap.Config.HARDWARE) {
            screenshot.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            screenshot
        }
        return try {
            pixels != null && (0 until pixels.height step 16).any { y ->
                (0 until pixels.width step 16).any { x -> pixels.getPixel(x, y) == WINDOW_MARKER }
            }
        } finally {
            if (pixels !== screenshot) pixels?.recycle()
            screenshot.recycle()
        }
    }

    private companion object {
        const val FAKE_TOKEN = "fake_capture_token"
        const val WINDOW_MARKER = 0xff35d37f.toInt()
    }
}
