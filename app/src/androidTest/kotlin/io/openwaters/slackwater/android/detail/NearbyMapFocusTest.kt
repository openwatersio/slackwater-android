package io.openwaters.slackwater.android.detail

import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.coordinate
import io.openwaters.slackwater.android.core.station.rankByDistance
import io.openwaters.slackwater.android.data.ReadingPreferences
import io.openwaters.slackwater.android.stations.StationListModel
import java.time.Instant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * The Nearby map takes no keyboard input. MapLibre makes its view clickable, and so focusable, as the map initialises;
 * out of touch mode the window then gave it focus and the detail page scrolled down to the map, hiding the title (#306).
 */
class NearbyMapFocusTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @After fun restoreTouchMode() = InstrumentationRegistry.getInstrumentation().setInTouchMode(true)

    @Test fun theNearbyMapNeverScrollsItsPageToItself() {
        val model = StationListModel.get(compose.activity)
        compose.waitUntil(60_000) { model.catalog.value != null }
        val catalog = requireNotNull(model.catalog.value)
        val station = requireNotNull(catalog.byId[StationId("noaa/9449880")])
        val rows = rankByDistance(catalog.byId.values.filter { it.id != station.id }, station.coordinate).take(3)
        // As after a keyboard or D-pad event, when the window hands focus to the first focusable view.
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        val scroll = ScrollState(0)
        compose.setContent {
            Column(Modifier.verticalScroll(scroll)) {
                Text(station.name)
                Spacer(Modifier.height(2000.dp))
                NearbyMap(station, rows, Instant.now(), ReadingPreferences()) {}
            }
        }
        // The pins' targets appear once the map has initialised and framed them, after MapView sets its own flags.
        compose.waitUntil(60_000) { compose.onAllNodesWithTag("nearby-pin-${rows.first().id.value}").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        assertEquals("The page scrolled to the map", 0, scroll.value)
    }
}
