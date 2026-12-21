package com.cydoniancitizen.bingee.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cydoniancitizen.bingee.R
import com.cydoniancitizen.bingee.core.designsystem.theme.BingeeTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IncompatibleDatabaseScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun displaysVersionedMessageForLegacyV9Database() {
        val title = context.getString(R.string.incompatible_db_title)
        val body = context.getString(R.string.incompatible_db_body_versioned, 9, 1)
        val hint = context.getString(R.string.incompatible_db_hint)

        composeRule.setContent {
            BingeeTheme {
                IncompatibleDatabaseScreen(foundVersion = 9, expectedVersion = 1)
            }
        }

        composeRule.onNodeWithText(title).assertIsDisplayed()
        composeRule.onNodeWithText(body).assertIsDisplayed()
        composeRule.onNodeWithText(hint).assertIsDisplayed()
    }

    @Test
    fun displaysVersionedMessageForLegacyV12Database() {
        val title = context.getString(R.string.incompatible_db_title)
        val body = context.getString(R.string.incompatible_db_body_versioned, 12, 1)

        composeRule.setContent {
            BingeeTheme {
                IncompatibleDatabaseScreen(foundVersion = 12, expectedVersion = 1)
            }
        }

        composeRule.onNodeWithText(title).assertIsDisplayed()
        composeRule.onNodeWithText(body).assertIsDisplayed()
    }

    @Test
    fun displaysUnknownMessageForUnreadableDatabase() {
        val title = context.getString(R.string.incompatible_db_title)
        val body = context.getString(R.string.incompatible_db_body_unknown, 1)

        composeRule.setContent {
            BingeeTheme {
                IncompatibleDatabaseScreen(foundVersion = null, expectedVersion = 1)
            }
        }

        composeRule.onNodeWithText(title).assertIsDisplayed()
        composeRule.onNodeWithText(body).assertIsDisplayed()
    }
}
