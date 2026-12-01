package io.openwaters.slackwater.android.core.timeline

import io.openwaters.slackwater.CurrentEvent
import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.station.SpeedUnitKind
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class HodographTest {
    private val origin = Instant.parse("2026-12-01T00:00:00Z")
    private val period = Hodograph.CYCLE.seconds.toDouble()

    /**
     * Water that turns: an ellipse 1.6 kn along an east–west axis and 1.0 kn across it, so the major-axis speed
     * crosses zero twice a cycle while the water still runs at a knot north or south. Sampled every minute.
     */
    private fun rotary(flag: Boolean = true): PredictionSeries.Current {
        val points = (0..48 * 60).map { minute ->
            val time = origin.plusSeconds(minute * 60L)
            val phase = 2 * PI * minute * 60 / period
            val east = 1.6 * cos(phase)
            val north = 1.0 * sin(phase)
            CurrentPoint(time, east, hypot(east, north), (Math.toDegrees(atan2(east, north)) + 360) % 360)
        }
        // The kit's maxima at the ellipse's ends along the axis; no slack, since the vector never reaches zero.
        val events = (0..4).flatMap { k ->
            listOf(CurrentEvent(origin.plusSeconds((k * period).roundToLong()), 1.6, CurrentEventKind.MAX_FLOOD, 90.0),
                CurrentEvent(origin.plusSeconds(((k + 0.5) * period).roundToLong()), -1.6, CurrentEventKind.MAX_EBB, 270.0))
        }.filter { it.time <= origin.plus(Duration.ofHours(48)) }
        return PredictionSeries.Current(points, events, 90.0, 270.0, hasCrossAxis = true, rotary = flag)
    }

    @Test
    fun aRotaryStationKeepsTheZeroLineAndAReversingOneDrawsThePair() {
        assertNull(ChartScene(rotary(), emptyList(), 0.5, false).thresholdLines)
        assertEquals(0.5, ChartScene(rotary(flag = false), emptyList(), 0.5, false).thresholdLines!!, 0.0)
    }

    @Test
    fun thePathIsOneCycleCentredOnTheSelectionWithTheSelectedVectorOnIt() {
        val selected = origin.plus(Duration.ofHours(20)).plusSeconds(17)
        val hodograph = Hodograph.of(ChartScene(rotary(), emptyList(), 0.5, false), selected, ZoneOffset.UTC, 1.2,
            SpeedUnitKind.KNOTS)!!
        assertEquals(selected.minus(Hodograph.CYCLE.dividedBy(2)), hodograph.path.first().at)
        assertEquals(selected.plus(Hodograph.CYCLE.dividedBy(2)), hodograph.path.last().at)
        assertEquals(selected, hodograph.selected.at)
        val phase = 2 * PI * Duration.between(origin, selected).seconds / period
        assertEquals(1.6 * cos(phase), hodograph.selected.east, 1e-3)
        assertEquals(1.0 * sin(phase), hodograph.selected.north, 1e-3)
        // Whole clock hours in the station's zone, twelve or thirteen of them in a cycle.
        assertTrue(hodograph.hours.size in 12..13)
        assertTrue(hodograph.hours.all { it.at.epochSecond % 3600 == 0L })
        val inKathmandu = Hodograph.of(ChartScene(rotary(), emptyList(), 0.5, false), selected, ZoneId.of("Asia/Kathmandu"),
            1.2, SpeedUnitKind.KNOTS)!!
        assertTrue(inKathmandu.hours.all { it.at.atZone(ZoneId.of("Asia/Kathmandu")).minute == 0 })
    }

    // Scrubber §17 scenario 24: the circle crossings are the strip's window edges, and its stops are the strip's stops.
    @Test
    fun theCircleCrossingsAreTheStripsWindowEdgesAndTheStopsAreTheStrips() {
        val threshold = 1.2
        val scene = ChartScene(rotary(), emptyList(), threshold, false)
        val selected = origin.plus(Duration.ofHours(24))
        val hodograph = Hodograph.of(scene, selected, ZoneOffset.UTC, threshold, SpeedUnitKind.KNOTS)!!
        val edges = hodograph.stops.filter { it.mark.stop == ChartStop.Open || it.mark.stop == ChartStop.Close }
        assertTrue("a cycle of this ellipse dips under the circle twice", edges.size >= 4)
        for (edge in edges) assertEquals(threshold, edge.point.speed, 0.01)
        val start = selected.minus(Hodograph.CYCLE.dividedBy(2))
        val end = selected.plus(Hodograph.CYCLE.dividedBy(2))
        assertEquals(scene.water.filter { it.at in start..end }, hodograph.stops.map { it.mark })
        // The major-axis speed crosses zero at a knot of cross-flow; nothing stops there in either view.
        val crossings = scene.points.zipWithNext().filter { (a, b) -> a.value.sign != b.value.sign }.map { it.second.at }
        assertTrue(crossings.isNotEmpty())
        for (crossing in crossings) {
            assertTrue(scene.water.none { Duration.between(it.at, crossing).abs() < Duration.ofMinutes(10) })
        }
    }

    @Test
    fun ringsAreWholeUnitsOfTheReadersSpeedUnitFitToTheLoadedSeries() {
        val scene = ChartScene(rotary(), emptyList(), 0.5, false)
        val at = origin.plus(Duration.ofHours(10))
        val knots = Hodograph.of(scene, at, ZoneOffset.UTC, 0.5, SpeedUnitKind.KNOTS)!!
        assertEquals(2, knots.rings)
        assertEquals(2.0, knots.extentKnots, 1e-9)
        val kmh = Hodograph.of(scene, at, ZoneOffset.UTC, 0.5, SpeedUnitKind.KILOMETRES_PER_HOUR)!!
        assertEquals(3, kmh.rings) // 1.6 kn is 2.96 km/h
        assertEquals(1, kmh.ringStep)
        val ms = Hodograph.of(scene, at, ZoneOffset.UTC, 0.5, SpeedUnitKind.METRES_PER_SECOND)!!
        assertEquals(1, ms.rings) // under a metre a second still draws one ring
        // A threshold past the water's speed widens the frame to hold its circle.
        assertEquals(3, Hodograph.of(scene, at, ZoneOffset.UTC, 2.5, SpeedUnitKind.KNOTS)!!.rings)
        // The rings hold still as the selection moves through the loaded series.
        assertEquals(knots.rings, Hodograph.of(scene, at.plus(Duration.ofHours(20)), ZoneOffset.UTC, 0.5, SpeedUnitKind.KNOTS)!!.rings)
    }

    @Test
    fun aTapFindsTheNearestInstantOnThePathBetweenSamples() {
        val selected = origin.plus(Duration.ofHours(12))
        val hodograph = Hodograph.of(ChartScene(rotary(), emptyList(), 0.5, false), selected, ZoneOffset.UTC, 0.5,
            SpeedUnitKind.KNOTS)!!
        val a = hodograph.path[hodograph.path.size / 3]
        val b = hodograph.path[hodograph.path.size / 3 + 1]
        // 40% of the way along a sample segment is 40% of the way through its minute, not the sample before it.
        val (hit, distance) = hodograph.nearest(a.east + (b.east - a.east) * 0.4, a.north + (b.north - a.north) * 0.4)!!
        assertEquals(a.at.plusMillis(24_000), hit.at)
        assertEquals(0.0, distance, 1e-9)
    }

    @Test
    fun aTapOnTheSelectedTipStaysThereThoughTheCyclesEndsMeetIt() {
        // The ellipse closes, so both ends of the cycle lie on the selected tip; the selection must not jump half a cycle.
        val selected = origin.plus(Duration.ofHours(12)).plusSeconds(30)
        val hodograph = Hodograph.of(ChartScene(rotary(), emptyList(), 0.5, false), selected, ZoneOffset.UTC, 0.5,
            SpeedUnitKind.KNOTS)!!
        val tip = hodograph.selected
        val (hit, _) = hodograph.nearest(tip.east + 0.02, tip.north + 0.01, tolerance = 0.03)!!
        assertTrue("Expected the tap near the tip to stay near $selected, got ${hit.at}",
            Duration.between(hit.at, selected).abs() < Duration.ofMinutes(10))
    }

    @Test
    fun thePathIsBlueInTheStripsOwnWindowsWhoseEdgesLieOnTheCircle() {
        val threshold = 1.2
        val scene = ChartScene(rotary(), emptyList(), threshold, false)
        val selected = origin.plus(Duration.ofHours(24))
        val hodograph = Hodograph.of(scene, selected, ZoneOffset.UTC, threshold, SpeedUnitKind.KNOTS)!!
        val start = selected.minus(Hodograph.CYCLE.dividedBy(2))
        val end = selected.plus(Hodograph.CYCLE.dividedBy(2))
        assertEquals(scene.windows.filter { it.end >= start && it.start <= end }.map { it.start to it.end }, hodograph.windows)
        assertTrue(hodograph.windows.isNotEmpty())
        for ((open, close) in hodograph.windows) for (edge in listOf(open, close)) if (edge in start..end)
            assertEquals(threshold, Hodograph.vector(scene.series.let { (it as PredictionSeries.Current).points }, edge)!!.speed, 0.01)
    }

    @Test
    fun anHourOnTheCyclesFirstInstantIsMarked() {
        // The cycle starts exactly on 04:00.
        val selected = origin.plus(Duration.ofHours(4)).plus(Hodograph.CYCLE.dividedBy(2))
        val hodograph = Hodograph.of(ChartScene(rotary(), emptyList(), 0.5, false), selected, ZoneOffset.UTC, 0.5,
            SpeedUnitKind.KNOTS)!!
        assertEquals(origin.plus(Duration.ofHours(4)), hodograph.hours.first().at)
        assertEquals(13, hodograph.hours.size)
    }

    @Test
    fun alertsLieOnThePathAndAHeldPeakKeepsTheRings() {
        val selected = origin.plus(Duration.ofHours(12))
        val scene = ChartScene(rotary(), emptyList(), 0.5, false)
        val alert = selected.plus(Duration.ofHours(2))
        val hodograph = Hodograph.of(scene, selected, ZoneOffset.UTC, 0.5, SpeedUnitKind.KNOTS,
            alerts = listOf(alert, selected.plus(Duration.ofHours(9))), peakKnots = 4.2)!!
        assertEquals(listOf(alert), hodograph.alerts.map { it.at })
        assertEquals(5, hodograph.rings)
    }

    @Test
    fun aTideOrAnUnknownVectorHasNoHodograph() {
        val tide = PredictionSeries.Tide(emptyList(), emptyList(), emptyList())
        assertNull(Hodograph.of(ChartScene(tide, emptyList(), 0.5, false), origin, ZoneOffset.UTC, 0.5, SpeedUnitKind.KNOTS))
        assertNull(Hodograph.of(ChartScene(rotary(), emptyList(), 0.5, false), origin.minusSeconds(60), ZoneOffset.UTC, 0.5,
            SpeedUnitKind.KNOTS))
    }
}
