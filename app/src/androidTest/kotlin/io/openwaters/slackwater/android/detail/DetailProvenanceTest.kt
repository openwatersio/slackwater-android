package io.openwaters.slackwater.android.detail

import android.content.res.Configuration
import android.content.res.Resources
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.core.prediction.StationCapabilities
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.data.SpeedUnit
import io.openwaters.slackwater.android.stations.StationListModel
import java.time.Instant
import java.util.Locale
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * Detail §10.1 and §10.3 at slackwater-ios 406c0fb: a current's source sentence and Station details say "Flood direction",
 * never "Flood sets". Android shows the sentence inside Station details, not in the footer (#304).
 */
class DetailProvenanceTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val scheduleDay = SemanticsMatcher("is a schedule day") {
        it.config.getOrElseNullable(SemanticsProperties.TestTag) { null }?.startsWith("schedule-day-") == true
    }

    private fun resources(tag: String): Resources = context.createConfigurationContext(
        Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }).resources

    @Test fun eachCurrentSourceHasItsOwnFooterSentence() {
        val en = resources("en-US")
        assertEquals("NOAA harmonic current prediction. Flood direction 41°T. Speeds use knots.",
            currentProvenance(en, StationCapabilities.HARMONIC_CURRENT, 40.6, SpeedUnit.KNOTS, "Rich Passage", null))
        assertEquals("NOAA harmonic current prediction. Flood direction 41°T. Speeds use km/h.",
            currentProvenance(en, StationCapabilities.HARMONIC_CURRENT, 40.6, SpeedUnit.KILOMETRES_PER_HOUR, "Rich Passage", null))
        assertEquals("NOAA subordinate station: The Narrows's slacks and maxima, corrected by published offsets. Flood direction 240°T.",
            currentProvenance(en, StationCapabilities.SUBORDINATE_CURRENT, 240.0, SpeedUnit.KNOTS, "0.2 nm South of", "The Narrows"))
        assertEquals("NOAA subordinate station: slacks and maxima, corrected by published offsets. Flood direction 240°T.",
            currentProvenance(en, StationCapabilities.SUBORDINATE_CURRENT, 240.0, SpeedUnit.KNOTS, "The Narrows", "The Narrows"))
        for (fit in listOf(StationCapabilities.FINAL_CURRENT, StationCapabilities.BOUNDED_CURRENT, StationCapabilities.PROVISIONAL_CURRENT)) {
            assertEquals("Downloaded from CHS (IWLS), then fitted and computed on this device. These are not CHS-published predictions. Flood direction 97°T.",
                currentProvenance(en, fit, 97.0, SpeedUnit.KNOTS, "Arran Rapids", null))
        }
        // Online and derived gates have their own footers, with no direction.
        assertNull(currentProvenance(en, StationCapabilities.ONLINE_CURRENT, 97.0, SpeedUnit.KNOTS, "Arran Rapids", null))
        assertNull(currentProvenance(en, StationCapabilities.DERIVED_TIMING, 97.0, SpeedUnit.KNOTS, "Gillard Passage", null))
        assertNull(currentProvenance(en, StationCapabilities.HARMONIC_CURRENT, null, SpeedUnit.KNOTS, "Rich Passage", null))
    }

    @Test fun footerTakesTheCatalogTranslationWithTheUnitTranslated() {
        assertEquals("Harmonische NOAA-Strömungsvorhersage. Flutstromrichtung 41°T. Geschwindigkeiten in Knoten.",
            currentProvenance(resources("de"), StationCapabilities.HARMONIC_CURRENT, 40.6, SpeedUnit.KNOTS, "Rich Passage", null))
        // The unit's name on its own: "solmu", not the "solmua" that follows a number (detail §10.1).
        assertEquals("NOAA:n harmoninen virtausennuste. Nousuvirtauksen suunta 41°T. Nopeuksien yksikkö on solmu.",
            currentProvenance(resources("fi"), StationCapabilities.HARMONIC_CURRENT, 40.6, SpeedUnit.KNOTS, "Rich Passage", null))
        assertEquals("NOAA従属観測所：潮止まりと最強流を公開補正値で調整しています。上げ潮流の流向は240°Tです。",
            currentProvenance(resources("ja"), StationCapabilities.SUBORDINATE_CURRENT, 240.0, SpeedUnit.KNOTS, "A", null))
    }

    @Test fun subordinateCurrentPageNamesItsReferenceAndBothDirections() {
        compose.setContent {
            StationDetailScreen(StationListModel.get(context), StationId("current:noaa/ACT5176"), Instant.parse("2026-11-06T18:00:00Z"), null, {}, {})
        }
        val footer = hasText("NOAA subordinate station: Chesapeake Bay Entrance, 2.0 nm N of Cape Henry Lt.'s slacks and maxima, " +
            "corrected by published offsets. Flood direction 240°T.")
        val notice = hasText("Predictions — not for navigation")
        compose.waitUntil(60_000) { compose.onAllNodes(notice).fetchSemanticsNodes().isNotEmpty() }
        // When the week lands off the main thread it pushes everything below it down the page, which can leave a row
        // just scrolled to off screen, so wait for it first.
        compose.waitUntil(60_000) { compose.onAllNodes(scheduleDay, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        // The notice is centred on the page, and the source sentence waits in Station details (#304).
        val layout = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNode(notice).performScrollTo().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layout) }
        val line = layout.single()
        val width = line.size.width.toFloat()
        assertEquals(width - line.getLineRight(0), line.getLineLeft(0), 1f)
        assertTrue("Expected the notice to span the page, was $width px", line.getLineLeft(0) > 0f)
        compose.onNode(footer).assertDoesNotExist()
        compose.onNodeWithText("Station details").performScrollTo().performClick()
        compose.onNode(footer).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Flood sets", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Flood direction · 240°T").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Ebb direction · 75°T").performScrollTo().assertIsDisplayed()
    }

    // Reedy Point is a reference bin the station list leaves out; the footer still names it.
    @Test fun subordinateCurrentNamesAReferenceTheListDoesNotShow() {
        compose.setContent {
            StationDetailScreen(StationListModel.get(context), StationId("current:noaa/ACT4266"), Instant.parse("2026-11-06T18:00:00Z"), null, {}, {})
        }
        val footer = hasText("NOAA subordinate station: Reedy Point's slacks and maxima, corrected by published offsets. Flood direction 129°T.")
        compose.waitUntil(60_000) { compose.onAllNodesWithText("Predictions — not for navigation").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(60_000) { compose.onAllNodes(scheduleDay, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Station details").performScrollTo().performClick()
        compose.waitUntil(60_000) { compose.onAllNodes(footer).fetchSemanticsNodes().isNotEmpty() }
        val model = StationListModel.get(context)
        compose.waitUntil(30_000) { model.catalog.value != null }
        assertNull(requireNotNull(model.catalog.value).byId[StationId("current:noaa/db0201@7")])
    }
}
