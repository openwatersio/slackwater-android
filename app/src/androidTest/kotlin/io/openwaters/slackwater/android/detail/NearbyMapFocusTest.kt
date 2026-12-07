package io.openwaters.slackwater.android.detail

import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.coordinate
import io.openwaters.slackwater.android.core.station.rankByDistance
import io.openwaters.slackwater.android.data.ReadingPreferences
import io.openwaters.slackwater.android.stations.StationListModel
import java.time.Instant
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.maplibre.android.maps.MapView

/**
 * The Nearby map takes no keyboard input, so neither it nor its attribution button can take focus. Out of touch mode a
 * focusable map takes the window's default focus, and the detail page scrolls down to it (#306).
 */
class NearbyMapFocusTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun theNearbyMapIsNeverFocusable() {
        val model = StationListModel.get(compose.activity)
        compose.waitUntil(60_000) { model.catalog.value != null }
        val catalog = requireNotNull(model.catalog.value)
        val station = requireNotNull(catalog.byId[StationId("noaa/9449880")])
        val rows = rankByDistance(catalog.byId.values.filter { it.id != station.id }, station.coordinate).take(3)
        compose.setContent { NearbyMap(station, rows, Instant.now(), ReadingPreferences()) {} }
        // The pins' targets appear once the map has initialised and framed them, after MapView sets its own focus flags.
        compose.waitUntil(60_000) { compose.onAllNodesWithTag("nearby-pin-${rows.first().id.value}").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        val maps = mutableListOf<MapView>()
        fun collect(view: View) {
            if (view is MapView) maps += view
            if (view is ViewGroup) for (i in 0 until view.childCount) collect(view.getChildAt(i))
        }
        compose.runOnUiThread { collect(compose.activity.window.decorView) }
        assertTrue("Expected the Nearby map's view", maps.isNotEmpty())
        for (map in maps) compose.runOnUiThread {
            assertFalse("Map or one of its views is focusable", map.hasFocusable())
            assertFalse("Map is focusable in touch mode", map.isFocusableInTouchMode)
        }
    }
}
