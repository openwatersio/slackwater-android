package io.openwaters.slackwater.android.detail

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.BuildConfig
import io.openwaters.slackwater.android.alerts.ReminderAccessStore
import io.openwaters.slackwater.android.core.planning.ReminderEntitlement
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.SpeedUnitKind
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.timeline.ChartScene
import io.openwaters.slackwater.android.core.timeline.ChartStop
import io.openwaters.slackwater.android.core.timeline.Hodograph
import io.openwaters.slackwater.android.data.AndroidPredictionRepository
import io.openwaters.slackwater.android.data.ReadingPreferences
import io.openwaters.slackwater.android.data.ReadingPreferencesStore
import io.openwaters.slackwater.android.data.RotaryChart
import io.openwaters.slackwater.android.stations.StationListModel
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.math.sign
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * Scrubber §17 scenario 24: a rotary station offers the curve and the hodograph, a reversing station with a published
 * minor axis does not, the switch is Premium, and the hodograph's circle crossings and stops are the strip's. The
 * stations are slackwater-database's own rotary flag fixtures: Stellwagen Basin's east end turns, and Golden Gate's
 * reverses despite its cross-flow (openwatersio/slackwater#592 has no shared rotary window fixture yet).
 */
class HodographConformanceTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val now = Instant.parse("2026-11-06T18:00:00Z")
    private val stellwagen = StationId("current:noaa/BOS1130")
    private val goldenGate = StationId("current:noaa/SFB1203")

    private fun load(id: StationId) = runBlocking {
        AndroidPredictionRepository(context).load(id, TimeSpan(now, now.plus(Duration.ofDays(7))), PredictionPurpose.DISPLAY)
    } as PredictionResult.Ready

    @Test fun theBundledRecordCarriesTheDatabasesRotaryClass() {
        val turning = load(stellwagen).series as PredictionSeries.Current
        assertTrue(turning.rotary)
        val reversing = load(goldenGate).series as PredictionSeries.Current
        assertTrue("Golden Gate publishes a minor axis", reversing.hasCrossAxis)
        assertFalse(reversing.rotary)
    }

    @Test fun theCircleCrossingsAreTheWindowEdgesAndAMajorAxisCrossingIsNoStop() {
        val series = load(stellwagen).series as PredictionSeries.Current
        // Stellwagen's water stays under the default half knot all week, so a window at that speed has no edges inside
        // it. The comfort current sits a little above the week's slowest water instead, which gives it edges to test.
        val threshold = Math.round((series.points.minOf { it.magnitudeKnots } + 0.2) * 10) / 10.0
        val scene = ChartScene(series, emptyList(), threshold, false)
        val zone = ZoneId.of("America/New_York")
        val edges = scene.water.filter { it.stop == ChartStop.Open || it.stop == ChartStop.Close }
        assertTrue("Expected Stellwagen's water to dip under $threshold kn in a week", edges.isNotEmpty())
        for (edge in edges) {
            val hodograph = Hodograph.of(scene, edge.at, zone, threshold, SpeedUnitKind.KNOTS)!!
            assertTrue(hodograph.stops.any { it.mark == edge })
            assertEquals("The window edge at ${edge.at} lies on the circle", threshold, hodograph.selected.speed, 0.02)
        }
        // Where the major-axis speed changes sign with water still running across the axis, no stop falls, in the
        // strip's stops or so in the hodograph's, which are the same list.
        val crossings = series.points.zipWithNext()
            .filter { (a, b) -> a.speedKnots.sign != b.speedKnots.sign && b.magnitudeKnots > 0.2 }.map { it.second.time }
        assertTrue("Expected major-axis crossings with cross-flow at a rotary station", crossings.isNotEmpty())
        for (crossing in crossings) assertTrue("A stop at the major-axis crossing $crossing", scene.water.none {
            it.stop == ChartStop.Slack && Duration.between(it.at, crossing).abs() < Duration.ofMinutes(10)
        })
        for (stop in scene.water) {
            val hodograph = Hodograph.of(scene, stop.at, zone, threshold, SpeedUnitKind.KNOTS) ?: continue
            assertEquals(scene.water.filter { Duration.between(stop.at, it.at).abs() <= Hodograph.CYCLE.dividedBy(2) },
                hodograph.stops.map { it.mark })
        }
    }

    @Test fun premiumSwitchesTheViewAndALapseKeepsTheChoiceWhileTheCurveShows() {
        assumeTrue("A build without Premium has no switch", BuildConfig.PREMIUM_ENABLED)
        val access = ReminderAccessStore.get(context)
        val store = ReadingPreferencesStore.get(context)
        val previousAccess = runBlocking { access.current() }
        val previousChart = runBlocking { store.preferences.first().getOrDefault(ReadingPreferences()).rotaryChart }
        suspend fun stored() = store.preferences.first().getOrThrow().rotaryChart
        try {
            runBlocking {
                access.update(ReminderEntitlement.Free)
                store.changeRotaryChart(RotaryChart.CURVE) { true }
            }
            var id by androidx.compose.runtime.mutableStateOf(goldenGate)
            compose.setContent { StationDetailScreen(StationListModel.get(context), id, now, null, {}, {}) }
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("detailTimeline").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("rotaryChartSwitch").assertDoesNotExist()

            compose.runOnIdle { id = stellwagen }
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("rotaryChartSwitch").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("detailHodograph").assertDoesNotExist()
            // Without Premium the switch opens the Premium sheet and the curve stays.
            compose.onNodeWithTag("rotaryChart-hodograph").performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Slackwater Premium").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(RotaryChart.CURVE, runBlocking { stored() })
            compose.onNodeWithText("Close").performClick()
            compose.onNodeWithTag("detailHodograph").assertDoesNotExist()

            // With Premium the switch draws the hodograph and stores the choice.
            runBlocking { access.update(ReminderEntitlement.Purchased) }
            compose.onNodeWithTag("rotaryChart-hodograph").performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("detailHodograph").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(RotaryChart.HODOGRAPH, runBlocking { stored() })
            compose.onNodeWithTag("rotaryChart-hodograph").assertIsSelected()

            // A lapse shows the curve and keeps the choice for when Premium returns.
            runBlocking { access.update(ReminderEntitlement.Free) }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("detailHodograph").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("rotaryChart-curve").assertIsSelected()
            assertEquals(RotaryChart.HODOGRAPH, runBlocking { stored() })
            runBlocking { access.update(ReminderEntitlement.Purchased) }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("detailHodograph").fetchSemanticsNodes().isNotEmpty() }
        } finally {
            runBlocking {
                access.update(previousAccess)
                store.changeRotaryChart(previousChart) { true }
            }
        }
    }

    @Test fun aBuildWithoutPremiumOffersNoSwitch() {
        assertNull(rotaryChartView(rotary = true, premiumBuild = false, premium = true, chosen = RotaryChart.HODOGRAPH))
        assertNull(rotaryChartView(rotary = false, premiumBuild = true, premium = true, chosen = RotaryChart.HODOGRAPH))
        assertEquals(RotaryChart.CURVE, rotaryChartView(rotary = true, premiumBuild = true, premium = false, chosen = RotaryChart.HODOGRAPH))
        assertEquals(RotaryChart.HODOGRAPH, rotaryChartView(rotary = true, premiumBuild = true, premium = true, chosen = RotaryChart.HODOGRAPH))
    }
}
