package io.openwaters.slackwater.android.detail

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.SpeedUnitKind
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.timeline.ChartScene
import io.openwaters.slackwater.android.core.timeline.Hodograph
import io.openwaters.slackwater.android.data.AndroidPredictionRepository
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.hypot
import kotlin.math.min
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * The hodograph's hour labels on the mounted chart at the two stations whose captures showed the trouble (#260): every
 * label drawn is a different number, sits nearest its own hour's dot, and lies clear of every mark, the selected vector,
 * every frame word and every other label. It reads the labels and marks the drawing laid out from the node's semantics,
 * and checks the marks against the geometry it derives from the laid-out size, so it holds at any density and width CI
 * runs and never samples pixels.
 */
class HodographHourLabelsTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun check(id: String, zoneId: String, selected: Instant) {
        val station = StationIdentity(StationId(id), id, "", Double.NaN, Double.NaN, StationKind.Current, timezone = zoneId)
        val series = runBlocking {
            AndroidPredictionRepository(context).load(station.id,
                TimeSpan(selected.minus(Duration.ofDays(1)), selected.plus(Duration.ofDays(6))), PredictionPurpose.DISPLAY)
        }.let { (it as PredictionResult.Ready).series as PredictionSeries.Current }
        var density = 1f
        var fontScale = 1f
        compose.setContent {
            density = LocalDensity.current.density
            fontScale = LocalDensity.current.fontScale
            Box(Modifier.fillMaxWidth()) {
                TimelineCanvas(station, series, emptyList(), selected, selected, showSky = false, controlsVisible = false,
                    hodograph = true)
            }
        }
        val node = compose.onNodeWithTag("detailHodograph").fetchSemanticsNode()
        val laid = node.config[HodographLayoutKey]
        val widthDp = node.size.width / density
        val heightDp = node.size.height / density
        val zone = ZoneId.of(zoneId)
        val peak = series.points.maxOf { it.magnitudeKnots }
        val hodograph = Hodograph.of(ChartScene(series, emptyList(), 0.5, false), selected, zone, 0.5, SpeedUnitKind.KNOTS,
            peakKnots = peak)!!
        val extra = (160f * (fontScale - 1)).coerceAtLeast(0f)
        val g = HodographGeometry(widthDp, HodographGeometry.TOP + extra, HodographGeometry.BOTTOM + extra, hodograph.extentKnots)

        // The marks the labels avoid are where the geometry puts the path's hours and the selected tip.
        for (hour in hodograph.hours) assertTrue("No dot at ${hour.at}", laid.marks.any {
            it.radius == HodographMarks.HOUR && hypot(it.x - g.x(hour.east), it.y - g.y(hour.north)) < 0.5f
        })
        assertTrue("No selected tip at ${g.x(hodograph.selected.east)}, ${g.y(hodograph.selected.north)}", laid.marks.any {
            it.radius == HodographMarks.TIP &&
                hypot(it.x - g.x(hodograph.selected.east), it.y - g.y(hodograph.selected.north)) < 1.5f
        })

        assertEquals(g.cx, laid.shaft.x0, 0.01f)
        assertEquals(g.cy, laid.shaft.y0, 0.01f)

        val clock24 = DateFormat.is24HourFormat(context)
        val locale = context.resources.configuration.locales[0]
        val hour = DateTimeFormatter.ofPattern(if (clock24) "H" else "h", locale)
        val texts = laid.labels.map { it.text }
        assertTrue("$id drew no hour labels", texts.isNotEmpty())
        assertEquals("$id drew a number twice: $texts", texts.distinct(), texts)
        for ((i, label) in laid.labels.withIndex()) {
            // The label names the hour whose dot lies nearest it.
            val nearest = hodograph.hours.minBy { hypot(g.x(it.east) - label.x, g.y(it.north) - label.y) }
            assertEquals("$id: ${label.text} sits nearest another hour", hour.format(nearest.at.atZone(zone)), label.text)
            val box = label.box
            assertTrue("$id: ${label.text} leaves the chart", box.left >= 0 && box.right <= widthDp && box.top >= g.top &&
                box.bottom <= min(g.bottom, heightDp))
            for (mark in laid.marks) assertFalse("$id: ${label.text} covers the mark at ${mark.x}, ${mark.y}",
                box.touches(mark.x, mark.y, mark.radius))
            assertFalse("$id: ${label.text} lies across the selected vector", box.crosses(laid.shaft))
            for (word in laid.frame) assertFalse("$id: ${label.text} covers a frame word", box.intersects(word))
            for (other in laid.labels.drop(i + 1)) assertFalse("$id: ${label.text} covers ${other.text}",
                box.intersects(other.box))
        }
    }

    /** Stellwagen Basin's east end at 5 PM on December 1, where 11 AM and 11 PM both fall on the path. */
    @Test fun stellwagenBasinLabelsEachHourOnceAndClearOfTheTip() =
        check("current:noaa/BOS1130", "America/New_York", Instant.parse("2026-12-01T22:00:00Z"))

    /** The San Francisco traffic separation buoy at 2 PM on December 1, whose slow water crowds its marks together. */
    @Test fun theSanFranciscoBuoyLabelsEachHourOnceAndClearOfItsMarks() =
        check("current:noaa/SFB1222", "America/Los_Angeles", Instant.parse("2026-12-01T22:00:00Z"))
}
