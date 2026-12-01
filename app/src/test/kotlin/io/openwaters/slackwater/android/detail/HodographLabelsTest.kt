package io.openwaters.slackwater.android.detail

import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.station.SpeedUnitKind
import io.openwaters.slackwater.android.core.timeline.ChartScene
import io.openwaters.slackwater.android.core.timeline.Hodograph
import io.openwaters.slackwater.android.core.timeline.HodographPoint
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

/** The hodograph's hour labels (current charts §10, #260): each number once, and none under a mark. */
class HodographLabelsTest {
    private val origin = Instant.parse("2026-11-06T00:00:00Z")
    private val period = Hodograph.CYCLE.seconds.toDouble()
    private val width = 320f
    private val compass = listOf("N", "E", "S", "W")
    /** A rough width for a text, wide enough to stand in for the device's font. */
    private val measure = { text: String, size: Float -> text.length * size * 0.6f }

    /**
     * A narrow ellipse, like Stellwagen's, so the path doubles back close to itself and to the origin, with a diurnal
     * inequality that keeps the cycle's two ends apart, as they are at the San Francisco buoy.
     */
    private val series = PredictionSeries.Current((0..72 * 60).map { minute ->
        val phase = 2 * PI * minute * 60 / period
        val east = 0.25 * cos(phase) + 0.1 + 0.25 * cos(phase / 2)
        val north = 0.6 * sin(phase)
        CurrentPoint(origin.plusSeconds(minute * 60L), east, hypot(east, north), (Math.toDegrees(atan2(east, north)) + 360) % 360)
    }, emptyList(), 90.0, 270.0, hasCrossAxis = true, rotary = true)
    private val scene = ChartScene(series, emptyList(), 0.5, false)

    private fun layout(selected: Instant, clock24: Boolean = false): Pair<Hodograph, HodographLayout> {
        val hodograph = Hodograph.of(scene, selected, ZoneOffset.UTC, 0.5, SpeedUnitKind.KNOTS, peakKnots = 1.0)!!
        val g = HodographGeometry(width, HodographGeometry.TOP, HodographGeometry.BOTTOM, hodograph.extentKnots)
        return hodograph to layoutHodograph(hodograph, g, width, ZoneOffset.UTC, Locale.US, clock24, compass, "kn", measure)
    }

    private fun hour(point: HodographPoint, clock24: Boolean) =
        DateTimeFormatter.ofPattern(if (clock24) "H" else "h", Locale.US).format(point.at.atZone(ZoneOffset.UTC))

    @Test fun aCycleThatShowsTheSameHourTwiceOnATwelveHourClockLabelsItOnce() {
        // 10:47:30 to 23:12:30: both 11 AM and 11 PM fall on the path.
        val selected = Instant.parse("2026-11-06T17:00:00Z")
        val (hodograph, laid) = layout(selected)
        val hour = DateTimeFormatter.ofPattern("h", Locale.US)
        val numbers = hodograph.hours.map { hour.format(it.at.atZone(ZoneOffset.UTC)) }
        assertEquals("Expected 11 AM and 11 PM on the path", 2, numbers.count { it == "11" })
        val drawn = laid.labels.map { it.text }
        assertEquals("Each number once: $drawn", drawn.distinct(), drawn)
        // A 24-hour clock tells the two apart, so both are drawn if there is room.
        val (_, day) = layout(selected, clock24 = true)
        assertEquals(day.labels.map { it.text }.distinct(), day.labels.map { it.text })
    }

    @Test fun noLabelCoversAMarkAFrameWordOrAnotherLabelAtAnySelection() {
        var flipped = 0
        for (minutes in 0 until 2 * 745 step 5) {
            val selected = origin.plus(Duration.ofHours(24)).plus(Duration.ofMinutes(minutes.toLong()))
            for (clock24 in listOf(false, true)) {
                val (hodograph, laid) = layout(selected, clock24)
                val g = HodographGeometry(width, HodographGeometry.TOP, HodographGeometry.BOTTOM, hodograph.extentKnots)
                val texts = laid.labels.map { it.text }
                assertEquals("Repeated numbers at $selected: $texts", texts.distinct(), texts)
                // The marks the layout avoids are every hour, stop, alert and the selected tip.
                assertEquals(hodograph.hours.size + hodograph.stops.size + hodograph.alerts.size + 1, laid.marks.size)
                assertTrue(laid.marks.any { it.x == g.x(hodograph.selected.east) && it.y == g.y(hodograph.selected.north) &&
                    it.radius == HodographMarks.TIP })
                for ((i, label) in laid.labels.withIndex()) {
                    val box = label.box
                    assertTrue("${label.text} off the chart at $selected", box.left >= 0 && box.right <= width)
                    for (mark in laid.marks) assertFalse("${label.text} covers a mark at $selected",
                        box.touches(mark.x, mark.y, mark.radius))
                    for (word in laid.frame) assertFalse("${label.text} covers a frame word at $selected", box.intersects(word))
                    for (other in laid.labels.drop(i + 1)) assertFalse("${label.text} covers ${other.text} at $selected",
                        box.intersects(other.box))
                    // Each label sits its offset off its own hour's dot.
                    val dot = hodograph.hours.filter { hour(it, clock24) == label.text }
                        .minBy { abs(hypot(g.x(it.east) - label.x, g.y(it.north) - label.y) - HodographMarks.LABEL_OFFSET) }
                    assertEquals(HodographMarks.LABEL_OFFSET, hypot(g.x(dot.east) - label.x, g.y(dot.north) - label.y), 0.01f)
                    if (hypot(label.x - g.cx, label.y - g.cy) < hypot(g.x(dot.east) - g.cx, g.y(dot.north) - g.cy)) flipped++
                }
            }
        }
        assertTrue("Expected some labels moved to the origin's side of the path", flipped > 0)
    }

    @Test fun aLabelTheTipWouldCoverMovesToTheOtherSideOfThePath() {
        // Find selections where the outward side of an hour's dot lies under the selected tip, and check that hour is
        // still labelled, on the other side, whenever that side is clear.
        var moved = 0
        for (minutes in 0 until 745 step 1) {
            val selected = origin.plus(Duration.ofHours(24)).plus(Duration.ofMinutes(minutes.toLong()))
            val (hodograph, laid) = layout(selected, clock24 = true)
            val g = HodographGeometry(width, HodographGeometry.TOP, HodographGeometry.BOTTOM, hodograph.extentKnots)
            val tipX = g.x(hodograph.selected.east); val tipY = g.y(hodograph.selected.north)
            for (hour in hodograph.hours) {
                val x = g.x(hour.east); val y = g.y(hour.north)
                val d = hypot(x - tipX, y - tipY)
                // The tip sits just outside this hour's dot, where the label would go, but not on the dot itself.
                if (d < 9f || d > 13f) continue
                val text = hour.at.atZone(ZoneOffset.UTC).hour.toString()
                val label = laid.labels.firstOrNull { it.text == text } ?: continue
                assertFalse(label.box.touches(tipX, tipY, HodographMarks.TIP))
                moved++
            }
        }
        assertTrue("Expected an hour beside the tip to keep its label", moved > 0)
    }
}
