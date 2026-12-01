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
    /** The person's alerts, every 2 h 50 min, so rings fall on the path at every selection. */
    private val alerts = (0..30).map { origin.plus(Duration.ofMinutes(170L * it + 25)) }
    private val start = origin.plus(Duration.ofHours(24))

    private fun layout(selected: Instant, clock24: Boolean = false, withAlerts: Boolean = false):
        Triple<Hodograph, HodographGeometry, HodographLayout> {
        val hodograph = Hodograph.of(scene, selected, ZoneOffset.UTC, 0.5, SpeedUnitKind.KNOTS,
            if (withAlerts) alerts else emptyList(), peakKnots = 1.0)!!
        val g = HodographGeometry(width, HodographGeometry.TOP, HodographGeometry.BOTTOM, hodograph.extentKnots)
        return Triple(hodograph, g,
            layoutHodograph(hodograph, g, width, ZoneOffset.UTC, Locale.US, clock24, compass, "kn", measure))
    }

    private fun hour(point: HodographPoint, clock24: Boolean) =
        DateTimeFormatter.ofPattern(if (clock24) "H" else "h", Locale.US).format(point.at.atZone(ZoneOffset.UTC))

    /** The hour mark a label names: the one of its number it sits one of the label offsets from. */
    private fun owner(hodograph: Hodograph, g: HodographGeometry, label: HourLabel, clock24: Boolean) =
        hodograph.hours.filter { hour(it, clock24) == label.text }.firstOrNull { dot ->
            val d = hypot(g.x(dot.east) - label.x, g.y(dot.north) - label.y)
            HodographMarks.LABEL_OFFSETS.any { abs(d - it) < 0.01f }
        }

    @Test fun aCycleThatShowsTheSameHourTwiceOnATwelveHourClockLabelsItOnce() {
        var repeated = 0
        var labelled = 0
        for (minutes in 0 until 2 * 745 step 5) {
            val selected = start.plus(Duration.ofMinutes(minutes.toLong()))
            val (hodograph, g, laid) = layout(selected)
            val numbers = hodograph.hours.map { hour(it, false) }
            val twice = numbers.groupBy { it }.filterValues { it.size > 1 }.keys
            val drawn = laid.labels.map { it.text }
            assertEquals("Each number once at $selected: $drawn", drawn.distinct(), drawn)
            if (twice.isEmpty()) continue
            repeated++
            // The number shows once, beside whichever of its two hours had room, nearer the selection first.
            if (twice.any { it in drawn }) labelled++
            for (label in laid.labels) assertNotNull(owner(hodograph, g, label, false))
        }
        assertTrue("Expected cycles holding one hour at both ends", repeated > 0)
        assertTrue("Expected a repeated hour still labelled once", labelled > 0)
    }

    @Test fun noLabelCoversAMarkTheVectorAFrameWordOrAnotherLabelAtAnySelection() {
        var flipped = 0
        var far = 0
        for (minutes in 0 until 2 * 745 step 5) {
            val selected = start.plus(Duration.ofMinutes(minutes.toLong()))
            for (clock24 in listOf(false, true)) {
                val (hodograph, g, laid) = layout(selected, clock24, withAlerts = true)
                assertTrue("Expected alerts on the path", hodograph.alerts.isNotEmpty())
                val texts = laid.labels.map { it.text }
                assertEquals("Repeated numbers at $selected: $texts", texts.distinct(), texts)
                // The marks the layout avoids are every hour, stop, alert and the selected tip, where the drawing puts them.
                assertEquals(hodograph.hours.size + hodograph.stops.size + hodograph.alerts.size + 1, laid.marks.size)
                for (alert in hodograph.alerts) assertTrue(laid.marks.any {
                    it.x == g.x(alert.east) && it.y == g.y(alert.north) && it.radius == HodographMarks.ALERT
                })
                assertTrue(laid.marks.any { it.x == g.x(hodograph.selected.east) && it.y == g.y(hodograph.selected.north) &&
                    it.radius == HodographMarks.TIP })
                assertEquals(HodographShaft(g.cx, g.cy, g.x(hodograph.selected.east), g.y(hodograph.selected.north)), laid.shaft)
                val dots = hodograph.hours.map { g.x(it.east) to g.y(it.north) }
                for ((i, label) in laid.labels.withIndex()) {
                    val box = label.box
                    assertTrue("${label.text} off the chart at $selected", box.left >= 0 && box.right <= width &&
                        box.top >= g.top && box.bottom <= g.bottom)
                    for (mark in laid.marks) assertFalse("${label.text} covers a mark at $selected",
                        box.touches(mark.x, mark.y, mark.radius))
                    assertFalse("${label.text} lies across the selected vector at $selected", box.crosses(laid.shaft))
                    for (word in laid.frame) assertFalse("${label.text} covers a frame word at $selected", box.intersects(word))
                    for (other in laid.labels.drop(i + 1)) assertFalse("${label.text} covers ${other.text} at $selected",
                        box.intersects(other.box))
                    // Each label sits one of its offsets off its own hour's dot, and nearer that dot than any other.
                    val dot = owner(hodograph, g, label, clock24)
                    assertNotNull("${label.text} sits off its own dot at $selected", dot)
                    val own = hypot(g.x(dot!!.east) - label.x, g.y(dot.north) - label.y)
                    assertEquals("${label.text} names another hour's dot at $selected", own,
                        dots.minOf { (x, y) -> hypot(x - label.x, y - label.y) }, 0.01f)
                    if (own > HodographMarks.LABEL_OFFSET + 0.01f) far++
                    if (hypot(label.x - g.cx, label.y - g.cy) < hypot(g.x(dot.east) - g.cx, g.y(dot.north) - g.cy)) flipped++
                }
            }
        }
        assertTrue("Expected some labels moved to the origin's side of the path", flipped > 0)
        assertTrue("Expected some labels moved farther out", far > 0)
    }

    @Test fun anHourTheSelectionFallsOnKeepsItsLabelClearOfTheTip() {
        // Selected on the whole hour, the tip covers that hour's dot, so both near places lie under its halo.
        var labelled = 0
        var hours = 0
        for (whole in 0 until 13) {
            val selected = start.plus(Duration.ofHours(whole.toLong()))
            val (hodograph, g, laid) = layout(selected, clock24 = true)
            val on = hodograph.hours.single { it.at == selected }
            hours++
            val label = laid.labels.firstOrNull { it.text == hour(on, true) } ?: continue
            assertEquals(HodographMarks.LABEL_OFFSETS.last(), hypot(g.x(on.east) - label.x, g.y(on.north) - label.y), 0.01f)
            assertFalse(label.box.touches(g.x(hodograph.selected.east), g.y(hodograph.selected.north), HodographMarks.TIP))
            labelled++
        }
        assertTrue("Expected most selected hours labelled, got $labelled of $hours", labelled * 2 > hours)
    }

    @Test fun aLabelOnTheVectorMovesOffIt() {
        // A box straddling the shaft crosses it, and one beside it does not.
        val shaft = HodographShaft(0f, 0f, 100f, 0f)
        assertTrue(LabelBox(40f, -3f, 50f, 3f).crosses(shaft))
        assertFalse(LabelBox(40f, 1.5f, 50f, 8f).crosses(shaft))
        assertFalse(LabelBox(101.5f, -3f, 110f, 3f).crosses(shaft))
    }
}
