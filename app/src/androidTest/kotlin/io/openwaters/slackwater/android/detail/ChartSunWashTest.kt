package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.core.graphics.ColorUtils
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.timeline.TimelineDay
import java.time.Instant
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * The daylight and night washes over the water on the mounted detail strip (scrubber §14). Android 8's hardware
 * renderer cannot compose two gradients, so a wash drawn that way paints solid white there.
 */
class ChartSunWashTest {
    @get:Rule val compose = createComposeRule()
    private val selected = Instant.parse("2026-11-06T18:00:00Z")
    private var density = 1f

    // A steady 1 kn flood keeps the fill one colour across each row, so a column clear of the washes is the colour
    // beneath them.
    private val series = PredictionSeries.Current(
        (-30..30).map { CurrentPoint(selected.plusSeconds(it * 3600L), 1.0) }, emptyList(), 90.0, 270.0,
    )

    // Daylight from five hours before the selected time to two before, then night until three hours after. At 200
    // seconds a dp on a 260 dp strip, the day band is full from 53.5 dp to 80.5 dp and the night band from 107.5 dp
    // to 170.5 dp; nothing washes left of 26.5 dp or right of 197.5 dp.
    private val days = listOf(
        TimelineDay(LocalDate.of(2026, 11, 6), sunrise = selected.minusSeconds(5 * 3600L),
            sunset = selected.minusSeconds(2 * 3600L)),
        TimelineDay(LocalDate.of(2026, 11, 7), sunrise = selected.plusSeconds(3 * 3600L)),
    )

    private fun PixelMap.at(xDp: Double, plotY: Double): Color =
        this[(xDp * density).roundToInt(), (height - (STRIP_DP - plotY) * density).roundToInt()]

    // Four 8-bit levels: room for the renderer's rounding and gradient dither, and less than a quarter of the night
    // wash's change to the water at full strength.
    private fun Color.near(other: Color) =
        abs(red - other.red) < 0.016f && abs(green - other.green) < 0.016f && abs(blue - other.blue) < 0.016f

    private fun Color.text() = "%.2f/%.2f/%.2f".format(red, green, blue)

    @Test fun theWashesFadeTheWaterBeneathThem() {
        val station = StationIdentity(StationId("test"), "Test", "", Double.NaN, Double.NaN, StationKind.Current)
        compose.setContent {
            density = LocalDensity.current.density
            Box(Modifier.width(260.dp)) {
                TimelineCanvas(station, series, days, selected, selected, Modifier.testTag("washPlot"),
                    showSky = false, controlsVisible = false)
            }
        }
        val pixels = compose.onNodeWithTag("washPlot").captureToImage().toPixelMap()
        // Below the curve at plot y 176 and clear of the threshold pair: one row where both washes are at full
        // strength, one partway down their fade, which runs from plot y 255 to the floor at 413, and one near the
        // floor, where a wash that kept its strength would end in a hard edge.
        for ((y, strength) in listOf(230.0, 330.0, 405.0).map { it to (1 - (it - 255.05) / (413 - 255.05)).coerceAtMost(1.0) }) {
            val water = pixels.at(12.0, y)
            assertTrue("the water at plot y $y is one colour across the row: ${water.text()} and " +
                pixels.at(240.0, y).text(), water.near(pixels.at(240.0, y)))
            for ((name, x, ink, alpha) in listOf(
                Wash("day", 67.0, 0xffa8cae0.toInt(), 0.22), Wash("night", 150.0, 0xff00101f.toInt(), 0.7),
            )) {
                val expected = Color(ColorUtils.compositeColors(
                    ColorUtils.setAlphaComponent(ink, (alpha * strength * 255).roundToInt()), water.toArgb()))
                val actual = pixels.at(x, y)
                assertTrue("the $name wash at plot y $y: expected ${expected.text()} over ${water.text()}, " +
                    "got ${actual.text()}", actual.near(expected))
            }
        }
    }

    private data class Wash(val name: String, val x: Double, val ink: Int, val alpha: Double)

    private companion object {
        /** `TimelineCanvas`'s strip height without a reach row or text-scale growth. */
        const val STRIP_DP = 413.0
    }
}
