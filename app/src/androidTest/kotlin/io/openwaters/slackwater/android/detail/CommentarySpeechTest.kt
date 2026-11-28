package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import io.openwaters.slackwater.CurrentEvent
import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.ExtremeKind
import io.openwaters.slackwater.TideExtreme
import io.openwaters.slackwater.TidePoint
import io.openwaters.slackwater.TideRatePoint
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.station.*
import java.time.*
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Rule
import org.junit.Test

/**
 * Scrubber §10: the commentary pill is compact, and its accessible label names the whole event with a full duration,
 * for example "Minimum ebb current in 4 hours, 36 minutes".
 */
class CommentarySpeechTest {
    @get:Rule val compose = createComposeRule()
    private val zone = ZoneId.of("America/Vancouver")
    private val start = Instant.parse("2026-11-06T16:00:00Z")
    private fun at(hours: Double) = start.plusSeconds((hours * 3600).toLong())
    private val current = StationIdentity(StationId("fixture/current"), "Fixture Pass", "", 49.1, -123.2, StationKind.Current, timezone = zone.id)
    private val tide = current.copy(id = StationId("fixture/tide"), kind = StationKind.Tide)

    /** Water that eases to a 0.7 kn lull at hour 6 without reversing, flooding or ([sign] −1) ebbing. */
    private fun lull(sign: Double) = PredictionSeries.Current(
        (0..72).map { CurrentPoint(at(it / 6.0), sign * (1.5 + 0.8 * cos(PI * it / 36.0))) },
        listOf(CurrentEvent(at(0.0), sign * 2.3, if (sign > 0) CurrentEventKind.MAX_FLOOD else CurrentEventKind.MAX_EBB),
            CurrentEvent(at(6.0), sign * 0.7, if (sign > 0) CurrentEventKind.MIN_FLOOD else CurrentEventKind.MIN_EBB),
            CurrentEvent(at(12.0), sign * 2.3, if (sign > 0) CurrentEventKind.MAX_FLOOD else CurrentEventKind.MAX_EBB)),
        60.0, 240.0)

    private fun spoken(station: StationIdentity, series: PredictionSeries, selected: Instant, expected: String, threshold: Double = 0.5,
                       prefix: Boolean = false) {
        compose.setContent {
            Column(Modifier.width(360.dp)) {
                TimelineCanvas(station, series, emptyList(), selected, selected, thresholdKnots = threshold, showSky = false)
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("detailCommentary").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("detailCommentary").assert(hasContentDescription(expected, substring = prefix))
    }

    @Test fun aFloodMinimum() = spoken(current, lull(1.0), at(5.0), "Minimum flood current in 1 hour")
    @Test fun aFloodMaximum() = spoken(current, lull(1.0), at(10.0), "Maximum flood current in 2 hours")
    @Test fun anEbbMinimum() = spoken(current, lull(-1.0), at(5.0), "Minimum ebb current in 1 hour")
    @Test fun anEbbMaximum() = spoken(current, lull(-1.0), at(10.0), "Maximum ebb current in 2 hours")

    // A reversing current through zero at hour 6.
    private val reversing = PredictionSeries.Current(
        (0..72).map { CurrentPoint(at(it / 6.0), 2.0 * cos(PI * it / 72.0)) },
        listOf(CurrentEvent(at(0.0), 2.0, CurrentEventKind.MAX_FLOOD), CurrentEvent(at(6.0), 0.0, CurrentEventKind.SLACK),
            CurrentEvent(at(12.0), -2.0, CurrentEventKind.MAX_EBB)), 60.0, 240.0)

    // With no comfort window, slack is the next stop.
    @Test fun aSlackWithAnHourAndMinutes() = spoken(current, reversing, at(4.75), "Slack current in 1 hour, 15 minutes", threshold = 0.0)
    // With a 0.5 kn window, about 29 minutes either side of the slack.
    @Test fun aSlackWindowOpening() = spoken(current, reversing, at(5.0), "Slack window in ", prefix = true)
    @Test fun aSlackWindowClosing() = spoken(current, reversing, at(6.1), "Slack window closes in ", prefix = true)

    // A 2 m swing, high at hour 4 and low at hour 10, fast enough to mark its fastest rise and fall.
    private val swing = run {
        val points = (0..72).map { TidePoint(at(it / 6.0), 2.0 + 2.0 * cos(PI * (it - 24) / 36.0)) }
        val rates = (0..72).map { TideRatePoint(at(it / 6.0), -2.0 * PI / 6.0 * sin(PI * (it - 24) / 36.0)) }
        PredictionSeries.Tide(points, rates, listOf(TideExtreme(at(4.0), 4.0, ExtremeKind.HIGH), TideExtreme(at(10.0), 0.0, ExtremeKind.LOW)))
    }

    @Test fun theFastestRise() = spoken(tide, swing, at(0.0), "Fastest rising tide in 1 hour")
    @Test fun aHighTide() = spoken(tide, swing, at(2.0), "High tide in 2 hours")
    @Test fun theFastestFall() = spoken(tide, swing, at(5.0), "Fastest falling tide in 2 hours")
    @Test fun aLowTide() = spoken(tide, swing, at(8.0), "Low tide in 2 hours")
}
