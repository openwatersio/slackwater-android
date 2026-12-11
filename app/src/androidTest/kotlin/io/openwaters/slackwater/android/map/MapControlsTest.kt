package io.openwaters.slackwater.android.map

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.os.LocaleList
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.FloatingIconButton
import io.openwaters.slackwater.android.MainActivity
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.data.BundledStationCatalog
import io.openwaters.slackwater.android.openStation
import io.openwaters.slackwater.android.stations.StationListModel
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

class MapBottomRowTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private class Row(val locate: Rect, val legend: Rect, val entries: List<Rect>, val list: Rect?, val row: Rect)

    // The map pads its bottom row 16 dp from each side, so a 320 dp phone, the narrowest CI runs, gives the row 288 dp.
    // A density below 1 fits a row wider than the screen, such as a tablet's, on a narrow phone.
    private fun bottomRow(width: Dp, fontScale: Float, listButton: Boolean = true, density: Float = 1f,
                          tides: String = "● Tides (ft)", currents: String = "➤ Currents (kn)"): Row {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density * density, fontScale)) {
                Box(Modifier.width(width).testTag("row")) {
                    MapBottomRow(modifier = Modifier.width(width), start = {
                        FloatingIconButton(R.drawable.ic_location_arrow, "Locate", {})
                    }, legend = {
                        MapLegend(tides, currents, "Not for navigation.", "Legend") {}
                    }, end = if (listButton) ({ FloatingIconButton(R.drawable.ic_list, "List", {}) }) else null)
                }
            }
        }
        fun bounds(matcher: SemanticsMatcher) = compose.onNode(matcher).fetchSemanticsNode().boundsInRoot
        val entries = compose.onAllNodesWithTag("map-legend-entry", useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }
        return Row(bounds(hasContentDescription("Locate")), bounds(hasTestTag("map-disclaimer")), entries,
            if (listButton) bounds(hasContentDescription("List")) else null, bounds(hasTestTag("row")))
    }

    private fun entryLayouts(): List<Pair<TextLayoutResult, Float>> =
        compose.onAllNodesWithTag("map-legend-entry", useUnmergedTree = true).fetchSemanticsNodes().map { node ->
            val layout = mutableListOf<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(it) }.single()
            layout to node.boundsInRoot.width
        }

    private fun assertCentred(row: Row) {
        assertTrue("Legend centre ${row.legend.center.x} is off the row's ${row.row.center.x}",
            abs(row.legend.center.x - row.row.center.x) <= 1f)
    }

    private fun assertEntriesInside(row: Row) {
        assertEquals(2, row.entries.size)
        for (entry in row.entries) assertTrue("Entry $entry runs outside the legend ${row.legend}",
            entry.left >= row.legend.left && entry.right <= row.legend.right)
        // Bounds alone hide a clipped line, so compare each laid-out line with the width the entry got.
        for ((layout, width) in entryLayouts()) for (line in 0 until layout.lineCount) {
            val drawn = layout.getLineRight(line) - layout.getLineLeft(line)
            assertTrue("${layout.layoutInput.text} line $line is $drawn px in $width px", drawn <= width + 1f)
        }
    }

    @Test fun legendSitsBetweenTheButtonsWithItsEntriesStackedAtNormalText() {
        val row = bottomRow(288.dp, 1f)
        val list = requireNotNull(row.list)
        assertTrue("Legend ${row.legend} overlaps locate ${row.locate}", row.legend.left >= row.locate.right)
        assertTrue("Legend ${row.legend} overlaps list $list", row.legend.right <= list.left)
        assertEquals(row.locate.center.y, row.legend.center.y, 1f)
        assertEquals(row.locate.center.y, list.center.y, 1f)
        assertEntriesInside(row)
        val (tides, currents) = row.entries
        assertTrue("Entries $tides and $currents aren't stacked", currents.top >= tides.bottom)
        assertCentred(row)
    }

    @Test fun legendRisesAboveTheButtonsWhenDoubleTextCantFitBetweenThem() {
        val row = bottomRow(288.dp, 2f)
        val list = requireNotNull(row.list)
        assertTrue("Legend ${row.legend} isn't above locate ${row.locate}", row.legend.bottom <= row.locate.top)
        assertTrue("Legend ${row.legend} isn't above list $list", row.legend.bottom <= list.top)
        assertTrue("Legend ${row.legend} is wider than the row ${row.row}", row.legend.left >= row.row.left && row.legend.right <= row.row.right)
        assertEntriesInside(row)
        assertCentred(row)
    }

    // Among the longest entries in the translations, at double text in a 200 dp split-screen pane: too wide for one line,
    // so it wraps inside the pill rather than being cut off.
    @Test fun aLongTranslationWrapsInsideTheRowRatherThanBeingCutOff() {
        val row = bottomRow(200.dp, 2f, tides = "● Vuorovedet (m)", currents = "➤ Virtaukset (km/h)")
        assertTrue(row.legend.bottom <= row.locate.top)
        assertTrue("The long entry didn't wrap", entryLayouts().any { (layout, _) -> layout.lineCount > 1 })
        for ((layout, _) in entryLayouts()) for (line in 0 until layout.lineCount) {
            val centre = (layout.getLineLeft(line) + layout.getLineRight(line)) / 2
            assertEquals("${layout.layoutInput.text} line $line isn't centred", layout.size.width / 2f, centre, 1f)
        }
        assertTrue("Legend ${row.legend} is wider than the row ${row.row}", row.legend.left >= row.row.left && row.legend.right <= row.row.right)
        assertEntriesInside(row)
    }

    // On a 379 dp row the entries sit side by side.
    @Test fun legendStaysCentredWithoutTheListButton() {
        val row = bottomRow(379.dp, 1f, listButton = false, density = 0.75f)
        assertEquals(379f, with(compose.density) { row.row.width.toDp().value } / 0.75f, 1f)
        assertTrue(row.legend.left >= row.locate.right)
        assertEntriesInside(row)
        val (tides, currents) = row.entries
        assertTrue("Entries $tides and $currents aren't side by side", currents.left >= tides.right && abs(currents.center.y - tides.center.y) <= 1f)
        assertCentred(row)
    }
}

private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
private val accessibility get() = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager

/** Why this device already shows the zoom panel, if it does: a hardware keyboard, or the accessibility services running. */
private fun zoomPanelAlreadyNeeded(): String? {
    val keyboard = context.resources.configuration.hasHardKeyboard()
    if (!accessibility.zoomControlsNeeded(keyboard)) return null
    val services = accessibility.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).map { it.id }
    return "The zoom panel already shows: hardware keyboard $keyboard, touch exploration ${accessibility.isTouchExplorationEnabled}, services $services"
}

/** Turns touch exploration on or off as TalkBack would, through the test's own accessibility connection. */
private fun ComposeTestRule.touchExploration(on: Boolean) {
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    val info = automation.serviceInfo
    val flag = AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
    info.flags = if (on) info.flags or flag else info.flags and flag.inv()
    automation.serviceInfo = info
    waitUntil("Touch exploration ${if (on) "on" else "off"}", 10_000) { accessibility.isTouchExplorationEnabled == on }
}

class MapControlsTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun mapShowsBothSeriesAndZoomControlsOnlyForAccessibility() {
        // The test checks the panel is absent before touch exploration, so it can't run where the panel already shows.
        val already = zoomPanelAlreadyNeeded()
        assumeTrue(already.orEmpty(), already == null)
        val model = StationListModel.get(context)
        val previous = runBlocking { model.listPreferences.preferences.first().getOrThrow().seriesFilter }
        val identities = runBlocking { BundledStationCatalog(context.assets).mapIdentities() }.associateBy { it.id.value }
        ActivityScenario.launch(MainActivity::class.java).use {
            try {
                compose.openStation("Friday Harbor", "San Juan Island")
                runBlocking { model.listPreferences.setSeriesFilter(StationSeries.Tide) }
                compose.waitUntil(30_000) { model.state.value?.filter == StationSeries.Tide }
                compose.onNodeWithText("Friday Harbor").performClick()
                compose.waitUntil(60_000) { compose.onAllNodesWithTag("map-disclaimer").fetchSemanticsNodes().isNotEmpty() }
                val stations = context.getString(R.string.map_stations)
                compose.onNodeWithTag("map-zoom-controls").assertDoesNotExist()
                compose.onNodeWithText(stations).assertDoesNotExist()
                compose.onNodeWithContentDescription(context.getString(R.string.map_zoom_in)).assertDoesNotExist()

                compose.touchExploration(true)
                compose.waitUntil("Zoom controls appear", 10_000) { compose.onAllNodesWithTag("map-zoom-controls").fetchSemanticsNodes().isNotEmpty() }
                val map = compose.onNodeWithTag("station-map").fetchSemanticsNode().boundsInRoot
                val controls = compose.onNodeWithTag("map-zoom-controls").fetchSemanticsNode().boundsInRoot
                assertTrue("Zoom controls $controls aren't in the top right of $map",
                    controls.right >= map.right - map.width / 4 && controls.top <= map.top + map.height / 4)
                // The buttons wait for the map's first viewport.
                val zoomOut = hasContentDescription(context.getString(R.string.map_zoom_out)) and isEnabled()
                compose.waitUntil("Zoom out is ready", 60_000) { compose.onAllNodes(zoomOut).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(zoomOut).performClick()
                compose.onNode(hasText(stations) and hasClickAction()).performClick()
                // With the list set to tides, the map still lists the area's current stations, each row naming its kind.
                fun listed(): List<StationIdentity> = compose.onAllNodes(hasAnyAncestor(isDialog()) and hasClickAction())
                    .fetchSemanticsNodes().mapNotNull { node ->
                        node.config.getOrNull(SemanticsProperties.TestTag)?.removePrefix("map-station:")?.let(identities::get)
                    }
                compose.waitUntil("Stations in view holds both series", 60_000) {
                    listed().map { it.series ?: StationSeries.Tide }.toSet() == setOf(StationSeries.Tide, StationSeries.Current)
                }
                val current = listed().first { it.series == StationSeries.Current }
                compose.onNodeWithTag("map-station:${current.id.value}")
                    .assertTextEquals("${current.name} · ${current.region} · ${context.getString(R.string.kind_current)}")
                assertEquals(StationSeries.Tide, model.state.value?.filter)
                compose.onNode(hasText(context.getString(R.string.close)) and hasAnyAncestor(isDialog())).performClick()

                compose.touchExploration(false)
                compose.waitUntil("Zoom controls leave", 10_000) { compose.onAllNodesWithTag("map-zoom-controls").fetchSemanticsNodes().isEmpty() }
            } finally {
                if (accessibility.isTouchExplorationEnabled) compose.touchExploration(false)
                runBlocking { model.listPreferences.setSeriesFilter(previous) }
            }
        }
    }
}

class MapTopControlsTest {
    @get:Rule val compose = createComposeRule()

    // A failed basemap's message and Retry, at double text on a 320 dp phone, are wider than the space beside the panel.
    // In Scottish Gaelic, whose "Stations in view" is among the longest, that label also crowds the zoom buttons.
    @Test fun aFailedBasemapsMessageSitsUnderTheZoomPanel() {
        val model = StationListModel.get(context)
        val engine = StationMapModel(context)
        val gaelic = context.inGaelic()
        compose.setContent {
            val base = LocalContext.current
            val localized = remember(base) { base.inGaelic() }
            val wrapped = remember(base) { object : ContextWrapper(base) { override fun getResources() = localized.resources } }
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f), LocalContext provides wrapped,
                LocalConfiguration provides localized.resources.configuration) {
                Box(Modifier.width(320.dp).fillMaxHeight()) {
                    MapScreen(model, engine, Instant.now(), "noaa/9449880", 1, {}, {}, {},
                        styleUrl = "https://map-test.invalid/style.json")
                }
            }
        }
        try {
            compose.touchExploration(true)
            // The first load reports Slow after 2 s if the failed lookup hasn't come back yet; both show Retry.
            val failed = hasText(gaelic.getString(R.string.map_failure)) or hasText(gaelic.getString(R.string.map_slow))
            compose.waitUntil("Basemap fails", 30_000) { compose.onAllNodes(failed).fetchSemanticsNodes().isNotEmpty() }
            compose.waitUntil("Zoom controls appear", 10_000) { compose.onAllNodesWithTag("map-zoom-controls").fetchSemanticsNodes().isNotEmpty() }
            val panel = compose.onNodeWithTag("map-zoom-controls").fetchSemanticsNode().boundsInRoot
            val retry = compose.onNodeWithText(gaelic.getString(R.string.map_retry)).fetchSemanticsNode().boundsInRoot
            val message = compose.onNode(failed).fetchSemanticsNode().boundsInRoot
            assertTrue("Message $message overlaps the panel $panel", message.top >= panel.bottom)
            assertTrue("Retry $retry overlaps the panel $panel", retry.top >= panel.bottom)
            assertTrue("Retry $retry is squeezed", with(compose.density) { retry.width.toDp() } >= 48.dp)
            compose.onNodeWithText(gaelic.getString(R.string.map_stations)).assertIsDisplayed()
            for (label in listOf(R.string.map_zoom_out, R.string.map_zoom_in)) {
                val button = compose.onNodeWithContentDescription(gaelic.getString(label)).assertIsDisplayed().fetchSemanticsNode()
                // The drawn button, 40 dp inside its 48 dp slot; touch bounds are padded to 48 dp however narrow it is.
                val width = with(compose.density) { button.boundsInRoot.width.toDp() }
                assertTrue("${gaelic.getString(label)} is $width wide", width >= 40.dp)
                assertTrue("${gaelic.getString(label)} ${button.boundsInRoot} runs outside the panel $panel",
                    button.boundsInRoot.left >= panel.left && button.boundsInRoot.right <= panel.right)
            }
        } finally {
            if (accessibility.isTouchExplorationEnabled) compose.touchExploration(false)
        }
    }
}

private fun Context.inGaelic(): Context =
    createConfigurationContext(Configuration(resources.configuration).apply { setLocales(LocaleList.forLanguageTags("gd")) })
