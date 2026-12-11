package io.openwaters.slackwater.android.stations

import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.SlackwaterTheme
import io.openwaters.slackwater.android.map.BasemapStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class StationChooserBasemapStatusTest {
    @get:Rule val compose = createComposeRule()

    @Test fun retryWrapsBelowBothMessagesAtDoubleTextInGaelic() {
        val status = mutableStateOf(BasemapStatus.Slow)
        var retries = 0
        val resources = showStatus(status, languageTag = "gd", scale = 2f, onRetry = { retries++ })

        val retryText = resources.getString(R.string.map_retry)
        val retry = compose.onNodeWithText(retryText)
        val retryLabel = compose.onNodeWithText(retryText, useUnmergedTree = true)
        val slowMessage = compose.onNodeWithText(resources.getString(R.string.map_slow))
        val unavailableMessage = compose.onNodeWithText(resources.getString(R.string.map_failure))
        for ((basemapStatus, message) in listOf(
            BasemapStatus.Slow to slowMessage,
            BasemapStatus.Unavailable to unavailableMessage,
        )) {
            compose.runOnIdle { status.value = basemapStatus }
            val messageBounds = message.assertIsDisplayed().getBoundsInRoot()
            val retryBounds = retry.assertIsDisplayed().assertHasClickAction().getBoundsInRoot()
            for (text in listOf(message, retryLabel)) {
                val layouts = mutableListOf<TextLayoutResult>()
                text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                assertFalse("Clipped text: ${layout.layoutInput.text}", layout.hasVisualOverflow)
            }
            assertTrue("The status message has no width", messageBounds.right > messageBounds.left)
            assertTrue("Retry should be below the status message", retryBounds.top >= messageBounds.bottom)
            retry.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
            retry.performClick()
        }
        compose.runOnIdle { assertEquals(2, retries) }
    }

    @Test fun retryStaysBesideAShortMessageAndDisappearsWhileRetrying() {
        val status = mutableStateOf(BasemapStatus.Unavailable)
        val resources = showStatus(status, languageTag = "en", scale = 1f, onRetry = {
            status.value = BasemapStatus.Retrying
        })
        val messageBounds = compose.onNodeWithText(resources.getString(R.string.map_failure))
            .assertIsDisplayed().getBoundsInRoot()
        val retry = compose.onNodeWithText(resources.getString(R.string.map_retry))
        val retryBounds = retry.assertIsDisplayed().getBoundsInRoot()
        assertTrue("Retry should be beside the status message", retryBounds.left >= messageBounds.right &&
            retryBounds.top < messageBounds.bottom && messageBounds.top < retryBounds.bottom)

        retry.performClick()
        compose.onNodeWithText(resources.getString(R.string.map_loading)).assertIsDisplayed()
        retry.assertDoesNotExist()
    }

    private fun showStatus(status: State<BasemapStatus>, languageTag: String, scale: Float, onRetry: () -> Unit): Resources {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags(languageTag))
            fontScale = scale
        }
        val resources = context.createConfigurationContext(configuration).resources
        compose.setContent {
            CompositionLocalProvider(
                LocalConfiguration provides configuration,
                LocalResources provides resources,
                LocalDensity provides Density(LocalDensity.current.density, scale),
            ) {
                SlackwaterTheme {
                    // The chooser takes 94% of a 320 dp screen, with 16 dp padding on each side.
                    Box(Modifier.width(269.dp)) {
                        StationChooserBasemapStatus(status.value, onRetry)
                    }
                }
            }
        }
        return resources
    }
}
