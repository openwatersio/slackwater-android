package io.openwaters.slackwater.android.detail

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.CurrentEvent
import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.timeline.ChartScene
import io.openwaters.slackwater.android.core.timeline.TimelineDay
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ScrubberRenderingTest {
    @get:Rule val compose = createComposeRule()
    private val selected = Instant.parse("2026-12-01T18:00:00Z")
    private val sixKnotInk = Color(0xffed974f)
    private val twelveKnotInk = Color(0xffc93a32)
    private val width = 280.dp
    private var density = 1f

    private fun current(peak: Double): PredictionSeries.Current {
        val points = listOf(0.0, 6.0, 6.0, peak, peak, peak, 6.0, 6.0, 0.0)
            .mapIndexed { index, knots -> CurrentPoint(selected.plusSeconds((index - 4) * 3600L), knots) }
        val turns = listOf(CurrentEvent(selected.plusSeconds(3600), peak, CurrentEventKind.MAX_FLOOD))
        return PredictionSeries.Current(points, turns, null, null)
    }

    private fun station(peak: Double) = StationIdentity(
        StationId("fixture/$peak"), "Fixture", "", 47.3, -122.5, StationKind.Current, timezone = "UTC",
    )

    @Test fun equalSpeedsKeepTheirThreadColorAcrossStationScales() {
        var peak by mutableStateOf(6.0)
        compose.setContent {
            density = LocalDensity.current.density
            Box(Modifier.width(width)) {
                TimelineCanvas(station(peak), current(peak), emptyList(), selected, selected.minusSeconds(8 * 3600),
                    Modifier.testTag("renderedStrip"), thresholdKnots = 0.0, showSky = false, controlsVisible = false)
            }
        }
        val sixOnSmall = threadY(6.0, 6.0, -2.5, sixKnotInk)
        compose.runOnIdle { peak = 12.0 }
        val sixOnLarge = threadY(12.0, 6.0, -2.5, sixKnotInk)
        assertTrue("6 kn should sit lower when the station also reaches 12 kn", sixOnLarge > sixOnSmall)
        threadY(12.0, 12.0, 0.5, twelveKnotInk)
    }

    @Test fun largeTextKeepsTheLeadAndBothPillsClearOfThePlot() {
        var fontScale by mutableStateOf(1f)
        var now by mutableStateOf(selected.minusSeconds(8 * 3600))
        var direction by mutableStateOf(LayoutDirection.Ltr)
        var stripWidth by mutableStateOf(width)
        val day = TimelineDay(LocalDate.parse("2026-12-01"))
        val targets = mutableListOf<Instant>()
        var returns = 0
        compose.setContent {
            density = LocalDensity.current.density
            CompositionLocalProvider(
                LocalDensity provides Density(density, fontScale),
                LocalLayoutDirection provides direction,
            ) {
                Box(Modifier.requiredWidth(stripWidth).verticalScroll(rememberScrollState())) {
                    TimelineCanvas(station(12.0), current(12.0), listOf(day), selected, now,
                        Modifier.testTag("renderedStrip"), thresholdKnots = 0.0, showSky = false,
                        onTarget = { targets += it }, onNow = { returns++ })
                }
            }
        }
        val resources = InstrumentationRegistry.getInstrumentation().targetContext.resources
        val lead = compose.onNode(hasContentDescription(resources.getString(R.string.spoken_knots), substring = true),
            useUnmergedTree = true)
        val commentary = compose.onNodeWithTag("detailCommentary")
        val nowPill = compose.onNodeWithTag("detailNow")
        val normalLead = lead.fetchSemanticsNode().boundsInRoot
        val normalPill = commentary.fetchSemanticsNode().boundsInRoot
        val normalPlot = threadY(12.0, 6.0, -2.5, sixKnotInk)
        assertTrue("Day and date should be visible at normal text", dayRowsAreVisible(0f))
        compose.runOnIdle { fontScale = 2f }
        val largeLead = lead.fetchSemanticsNode().boundsInRoot
        val largePlot = threadY(12.0, 6.0, -2.5, sixKnotInk, extraDp = 160f)
        assertTrue("Lead growth must exceed the pill font cap: ${normalLead.height} to ${largeLead.height}",
            largeLead.height > 1.3f * normalLead.height)
        assertTrue("The rendered plot should be lower at large text", largePlot > normalPlot)
        assertTrue("The rendered day and date should move down with the plot",
            !dayRowsAreVisible(0f) && dayRowsAreVisible(160f))
        val strip = compose.onNodeWithTag("renderedStrip").fetchSemanticsNode().boundsInRoot
        val plotTop = strip.top + (170f + 160f) * density
        for (layoutDirection in LayoutDirection.entries) for (nowOnLeft in listOf(true, false)) {
            compose.runOnIdle {
                direction = layoutDirection
                now = selected.plusSeconds(if (nowOnLeft) -8 * 3600 else 8 * 3600)
            }
            val event = commentary.fetchSemanticsNode().boundsInRoot
            val jump = nowPill.fetchSemanticsNode().boundsInRoot
            assertEquals("Both pills share a row", event.center.y, jump.center.y, 1f)
            val readingLine = strip.center.x - event.width / 2
            val expectedLeft = if (nowOnLeft) maxOf(readingLine, jump.right + 4 * density)
                else minOf(readingLine, jump.left - 4 * density - event.width)
            assertEquals("Commentary moves only as far as needed to clear Now", expectedLeft, event.left, 1.5f)
            assertTrue("Pills overlap: commentary=$event Now=$jump",
                if (nowOnLeft) jump.right <= event.left else event.right <= jump.left)
            assertTrue("Pills should move below the lead and stay above the plot",
                event.top > normalPill.top && event.top >= largeLead.bottom && maxOf(event.bottom, jump.bottom) <= plotTop)
            assertEquals("Caption scale is capped independently of the lead", 1.3f, pillCaption("detailNow").layoutInput.density.fontScale, .01f)
            assertTrue("A narrow English strip keeps its event and countdown visible", !pillCaption("detailCommentary").isLineEllipsized(0))
            commentary.performClick()
            nowPill.performClick()
        }
        assertEquals(List(4) { selected.plusSeconds(3600) }, targets)
        assertEquals(4, returns)

        compose.runOnIdle {
            stripWidth = 480.dp
            fontScale = 1f
            direction = LayoutDirection.Ltr
        }
        for (hours in listOf(-8, 0, 8)) {
            compose.runOnIdle { now = selected.plusSeconds(hours * 3600L) }
            val line = compose.onNodeWithTag("renderedStrip").fetchSemanticsNode().boundsInRoot.center.x
            assertEquals("With room, commentary stays on the reading line",
                line, commentary.fetchSemanticsNode().boundsInRoot.center.x, 1f)
        }
    }

    @Test fun aLoneNowPillFitsItsFrenchCaptionOnANarrowStrip() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.CANADA_FRENCH) }
        val french = context.createConfigurationContext(config)
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides french,
                LocalConfiguration provides config,
                LocalDensity provides Density(LocalDensity.current.density, 2f),
            ) {
                Box(Modifier.width(220.dp)) {
                    TimelineCanvas(station(12.0), current(12.0).copy(events = emptyList()), emptyList(), selected,
                        selected.minusSeconds(8 * 3600), thresholdKnots = 0.0, showSky = false)
                }
            }
        }
        compose.onNodeWithTag("detailCommentary").assertDoesNotExist()
        val caption = pillCaption("detailNow")
        assertTrue("Now has the full row when there is no commentary", !caption.isLineEllipsized(0))
    }

    @Test fun translatedPillsKeepBothCaptionsOnAPhoneWidth() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.CANADA_FRENCH) }
        val french = context.createConfigurationContext(config)
        var fontScale by mutableStateOf(1f)
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides french,
                LocalConfiguration provides config,
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
            ) {
                Box(Modifier.requiredWidth(360.dp)) {
                    TimelineCanvas(station(12.0), current(12.0), emptyList(), selected, selected.minusSeconds(8 * 3600),
                        thresholdKnots = 0.0, showSky = false)
                }
            }
        }
        for (scale in listOf(1f, 2f)) {
            compose.runOnIdle { fontScale = scale }
            assertTrue("French commentary should fit at ${scale * 100}%", !pillCaption("detailCommentary").isLineEllipsized(0))
            assertTrue("French Now should fit at ${scale * 100}%",
                !pillCaption("detailNow").isLineEllipsized(0))
        }
    }

    private fun pillCaption(tag: String): TextLayoutResult {
        val layout = mutableListOf<TextLayoutResult>()
        compose.onNode(hasAnyAncestor(hasTestTag(tag)) and SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult),
            useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        return layout.single()
    }

    private fun dayRowsAreVisible(extraDp: Float): Boolean {
        val pixels = compose.onNodeWithTag("renderedStrip").captureToImage().toPixelMap()
        // Fallback noon is 6 hours left of the lead in this fixture, beyond the plotted curve.
        val noon = pixels.width / 2f - 6 * 18 * density
        val columns = (noon - 22 * density).roundToInt()..(noon + 22 * density).roundToInt()
        return listOf(364, 381).all { baseline ->
            val rows = ((baseline - 14 + extraDp) * density).roundToInt()..((baseline + extraDp) * density).roundToInt()
            rows.any { y -> columns.any { x -> pixels[x, y].let { it.red > .88f && it.green > .88f && it.blue > .88f } } }
        }
    }

    private fun threadY(peak: Double, knots: Double, hours: Double, ink: Color, extraDp: Float = 0f): Float {
        val pixels = compose.onNodeWithTag("renderedStrip").captureToImage().toPixelMap()
        val geometry = ChartScene(current(peak), emptyList(), 0.0, false).fit(selected, width.value, false)
        val x = (pixels.width / 2f + hours * 18 * density).roundToInt()
        val y = ((geometry.y(knots) + extraDp) * density).roundToInt()
        val actual = (y - 2..y + 2).map { pixels[x, it] }
        assertTrue("Expected ${knots} kn thread $ink at ($x, $y) on the ${peak} kn station; read $actual",
            actual.any { abs(it.red - ink.red) < .03f && abs(it.green - ink.green) < .03f && abs(it.blue - ink.blue) < .03f })
        return y.toFloat()
    }
}
