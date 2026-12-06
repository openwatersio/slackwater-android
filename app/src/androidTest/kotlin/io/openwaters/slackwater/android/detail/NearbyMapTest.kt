package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.station.RankedStation
import io.openwaters.slackwater.android.data.ReadingPreferences
import io.openwaters.slackwater.android.core.station.rankByDistance
import io.openwaters.slackwater.android.core.station.coordinate
import io.openwaters.slackwater.android.map.LocalOpenStationMap
import io.openwaters.slackwater.android.map.StationMapModel
import io.openwaters.slackwater.android.stations.StationListModel
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Detail §11: Nearby's map is the main map's basemap and pins, framed on the station and the ones listed (#306). */
class NearbyMapTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val model get() = StationListModel.get(context)

    private fun station(id: String): StationIdentity {
        compose.waitUntil(60_000) { model.catalog.value != null }
        return requireNotNull(model.catalog.value?.byId?.get(StationId(id))) { id }
    }

    @Test fun eachListedStationHasAPinThatOpensIt() {
        val station = station("noaa/9449880")
        val opened = mutableListOf<StationId>()
        val mapped = mutableListOf<StationIdentity>()
        compose.setContent {
            CompositionLocalProvider(LocalOpenStationMap provides { mapped += it }) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DetailRelated(station, null, model, { opened += it }, nearby = true, now = Instant.now())
                }
            }
        }
        compose.waitUntil(60_000) { compose.onAllNodesWithTag("nearby-map").fetchSemanticsNodes().isNotEmpty() }
        val shown = compose.onAllNodes(hasTestTagPrefix("nearby-station-")).fetchSemanticsNodes()
            .map { it.config[androidx.compose.ui.semantics.SemanticsProperties.TestTag].removePrefix("nearby-station-") }
        assertTrue("Expected Nearby to list stations", shown.isNotEmpty())
        // The pins' targets appear once the map has framed them, one per listed station.
        compose.waitUntil(60_000) { compose.onAllNodes(hasTestTagPrefix("nearby-pin-")).fetchSemanticsNodes().size == shown.size }
        // The nearest station's target is on top, so a tap on its pin always opens it.
        val first = shown.first()
        compose.onNodeWithTag("nearby-pin-$first").performScrollTo().performClick()
        assertEquals(listOf(StationId(first)), opened)
        // The rest of the map opens the full map at this station: tap a spot clear of every pin's target.
        val map = compose.onNodeWithTag("nearby-map").performScrollTo()
        val bounds = map.fetchSemanticsNode().boundsInRoot
        val pins = compose.onAllNodes(hasTestTagPrefix("nearby-pin-")).fetchSemanticsNodes().map { it.boundsInRoot }
        val clear = (1..9).flatMap { x -> (1..9).map { y -> Offset(bounds.width * x / 10, bounds.height * y / 10) } }
            .first { spot -> pins.none { it.contains(spot + bounds.topLeft) } }
        map.performTouchInput { click(clear) }
        assertEquals(listOf(station.id), mapped.map { it.id })
    }

    @Test fun stackedPinsOpenTheNearerStation() {
        val station = station("noaa/9449880")
        val catalog = requireNotNull(model.catalog.value)
        val near = rankByDistance(catalog.byId.values.filter { it.id != station.id }, station.coordinate).first()
        // A second, farther station on the same spot, as a tide gauge and a current station at one pier are.
        val twin = RankedStation(near.identity.copy(id = StationId("test/twin"), kind = StationKind.Restricted), near.distanceKm)
        val opened = mutableListOf<StationId>()
        compose.setContent { NearbyMap(station, listOf(near, twin), Instant.now(), ReadingPreferences()) { opened += it } }
        compose.waitUntil(60_000) { compose.onAllNodes(hasTestTagPrefix("nearby-pin-test")).fetchSemanticsNodes().isNotEmpty() }
        val nearBounds = compose.onNodeWithTag("nearby-pin-${near.id.value}").fetchSemanticsNode().boundsInRoot
        assertEquals(nearBounds, compose.onNodeWithTag("nearby-pin-test/twin").fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithTag("nearby-map").performTouchInput {
            click(nearBounds.center - compose.onNodeWithTag("nearby-map").fetchSemanticsNode().boundsInRoot.topLeft)
        }
        assertEquals(listOf(near.id), opened)
    }

    @Test fun pinsCarryTheMainMapsReadings() {
        val station = station("noaa/9449880")
        val catalog = requireNotNull(model.catalog.value)
        val rows = rankByDistance(catalog.byId.values.filter { it.id != station.id }, station.coordinate).take(6)
        val pins = runBlocking { StationMapModel(context).pinsFor(listOf(station) + rows.map { it.identity }, Instant.now()) }
        assertEquals(listOf(station.id) + rows.map { it.id }, pins.map { it.station.id })
        // Bundled NOAA tides always read, so the station's own pin has a value, as the main map's does when zoomed in.
        assertTrue("Expected a reading on ${station.id}", pins.first().state != io.openwaters.slackwater.android.core.map.MapPinState())
    }

    private fun hasTestTagPrefix(prefix: String) = SemanticsMatcher("test tag starts with $prefix") {
        it.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.TestTag) { null }?.startsWith(prefix) == true
    }
}
