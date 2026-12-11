package io.openwaters.slackwater.android.map

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import io.openwaters.slackwater.android.MainActivity
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.keyboardPixels
import io.openwaters.slackwater.android.openStation
import io.openwaters.slackwater.android.read
import io.openwaters.slackwater.android.systemBarsBottom
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.core.station.StationSeries
import io.openwaters.slackwater.android.stations.StationListModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class MapConformanceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun stationHeaderOpensSelectedPinAndPreviewReturnsToDetail() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = StationListModel.get(context)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.openStation("Friday Harbor", "San Juan Island")
            val previous = runBlocking { model.listPreferences.preferences.first().getOrThrow().seriesFilter }
            try {
                runBlocking { model.listPreferences.setSeriesFilter(StationSeries.Current) }
                compose.waitUntil(30_000) { model.state.value?.filter == StationSeries.Current }
                compose.onNodeWithText("Friday Harbor").performClick()
                val preview = hasContentDescription("Friday Harbor, San Juan Island", substring = true)
                compose.waitUntil(60_000) { compose.onAllNodes(preview).fetchSemanticsNodes().isNotEmpty() }
                assertEquals(StationSeries.Current, model.state.value?.filter)
                compose.onNodeWithTag("station-map").assertIsDisplayed()
                // The map has no series filter of its own, so the tide station's preview shows under a list set to
                // currents, and the list keeps its filter.
                compose.onNode(preview).assertExists()
                compose.onNode(hasText(context.getString(R.string.list_filter_all)) and hasAnyAncestor(hasTestTag("station-map")))
                    .assertDoesNotExist()
                assertEquals(StationSeries.Current, model.state.value?.filter)
                compose.onNodeWithTag("map-disclaimer").performClick()
                compose.onNodeWithText("Tide heights").assertIsDisplayed()
                compose.onNode(hasText("Close") and hasAnyAncestor(isDialog())).performClick()
                compose.onNode(preview).performClick()
                compose.onNodeWithText("Friday Harbor").assertIsDisplayed()
            } finally {
                runBlocking { model.listPreferences.setSeriesFilter(previous) }
            }
        }
    }

    // Search raises the keyboard and opening a result closes it. Before MainActivity resized for the keyboard, Android 8
    // left the keyboard's height in the page's bottom inset after it closed, so the map stacked its preview and its row
    // of buttons and legend a keyboard's height up.
    @Test fun mapControlsSitOnTheBottomEdgeAfterSearchClosesTheKeyboard() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(30_000) { compose.onAllNodesWithContentDescription("Search").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Search").performClick()
            compose.onNode(hasSetTextAction()).performTextInput("Friday Harbor")
            // Typing goes through semantics, so only a device with an on-screen keyboard shows one here.
            val raised = try {
                compose.waitUntil(10_000) { scenario.read { it.keyboardPixels() } > 0 }
                true
            } catch (_: ComposeTimeoutException) {
                false
            }
            assumeTrue("This device shows no on-screen keyboard for search", raised)
            val card = hasContentDescription("Friday Harbor, San Juan Island", substring = true)
            compose.waitUntil(60_000) { compose.onAllNodes(card).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodes(card).onFirst().performClick()
            compose.onNodeWithText("Friday Harbor").performClick()
            compose.waitUntil(60_000) { compose.onAllNodes(card).fetchSemanticsNodes().isNotEmpty() }
            compose.waitUntil(10_000) { scenario.read { it.keyboardPixels() } == 0 }
            compose.waitForIdle()

            val systemBottom = scenario.read { it.systemBarsBottom() }
            val map = compose.onNodeWithTag("station-map").fetchSemanticsNode().boundsInRoot
            // The buttons and legend share a row centred on its tallest member, which ends on the row's bottom edge.
            val buttons = listOf(R.string.map_locate, R.string.map_list).flatMap { label ->
                compose.onAllNodesWithContentDescription(context.getString(label)).fetchSemanticsNodes()
            }
            assertTrue("No map buttons", buttons.isNotEmpty())
            val legend = compose.onNodeWithTag("map-disclaimer").fetchSemanticsNode().boundsInRoot
            val buttonsBottom = maxOf(buttons.maxOf { it.touchBoundsInRoot.bottom }, legend.bottom)
            val preview = compose.onNode(card).fetchSemanticsNode().boundsInRoot
            // The control column pads 12 dp above the system bars and nothing else.
            val padding = with(compose.density) { 12.dp.toPx() }
            val gap = map.bottom - systemBottom - buttonsBottom
            assertTrue("Buttons end $gap px above the system bars, not ${padding} px", kotlin.math.abs(gap - padding) <= 1)
            val rowTop = minOf(buttons.minOf { it.touchBoundsInRoot.top }, legend.top)
            assertTrue("Preview bottom ${preview.bottom} overlaps the bottom row from $rowTop", preview.bottom <= rowTop)
        }
    }
}
