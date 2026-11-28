package io.openwaters.slackwater.android.core.prediction

import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.CurrentState
import io.openwaters.slackwater.android.core.downloads.fillUnknownAxis
import io.openwaters.slackwater.android.core.downloads.vectorPoint
import io.openwaters.slackwater.android.core.station.StationId
import java.time.Instant
import kotlin.math.PI
import kotlin.math.cos
import org.junit.Assert.*
import org.junit.Test

/** CHS data model §4 and scrubber §13.2: an online gate's readings, slacks and windows come from its full vectors. */
class BoundedCurrentVectorsTest {
    private val start = Instant.parse("2026-08-22T00:00:00Z")
    private fun t(i: Int) = start.plusSeconds(900L * i)
    private val flood = 135.0
    private val ebb = 315.0
    private val id = StationId("chs-fixture")

    /** A sample of [speed] knots setting [direction], with its signed flood-axis share. */
    private fun v(i: Int, speed: Double, direction: Double) =
        CurrentPoint(t(i), speed * cos((direction - flood) * PI / 180), speed, direction)
    private fun unknown(i: Int, speed: Double) = CurrentPoint(t(i), 0.0, speed, null, magnitudeIsKnown = true)

    private fun ready(points: List<CurrentPoint>): PredictionSeries.Current {
        val result = BoundedPredictions.current(id, TimeSpan(points.first().time, points.last().time), fillUnknownAxis(points), flood, ebb)
        return (result as PredictionResult.Ready).series as PredictionSeries.Current
    }
    private val slacks: PredictionSeries.Current.() -> List<Instant> get() = { events.filter { it.kind == CurrentEventKind.SLACK }.map { it.time } }

    @Test fun aReadingIsTheFullSpeedAndSet() {
        // 2.0 kn setting 195°, 60° off a 135° flood axis: 1.0 kn on the axis.
        val series = ready(listOf(v(0, 2.0, 195.0), v(1, 2.0, 195.0), v(2, 2.0, 195.0)))
        val reading = requireNotNull(series.readingAt(t(1)))
        assertEquals(2.0, reading.magnitudeKnots, 1e-9)
        assertEquals(195.0, reading.directionDegrees!!, 1e-6)
    }

    @Test fun anAxisCrossingWithCrossFlowIsNotSlack() {
        // 2 kn straight across the channel between a flood and an ebb sample.
        val series = ready(listOf(v(0, 1.0, 135.0), v(1, 2.0, 225.0), v(2, 1.0, 315.0)))
        assertTrue(series.slacks().isEmpty())
        val reading = requireNotNull(series.readingAt(t(1)))
        assertNotEquals(CurrentState.SLACK, reading.state)
        assertEquals(2.0, reading.magnitudeKnots, 1e-9)
        assertTrue(series.windows(0.5, java.time.Duration.ofMinutes(15)).isEmpty())
    }

    @Test fun aReversalAlongTheAxisIsStillSlack() {
        val series = ready(listOf(v(0, 1.0, 135.0), v(1, 0.0, 135.0), v(2, 1.0, 315.0)))
        assertEquals(listOf(t(1)), series.slacks())
        assertEquals(CurrentState.SLACK, series.readingAt(t(1))?.state)
    }

    @Test fun aBearinglessSampleAtAReversalKeepsItsSpeedWithoutClaimingSlack() {
        val series = ready(listOf(v(0, 1.0, 135.0), unknown(1, 2.0), v(2, 1.0, 315.0)))
        assertTrue(series.slacks().isEmpty())
        val reading = requireNotNull(series.readingAt(t(1)))
        assertEquals(2.0, reading.magnitudeKnots, 1e-9)
        assertNull(reading.directionDegrees)
    }

    @Test fun aPeakNextToAFasterBearinglessSampleIsOmitted() {
        // The known samples peak at 2.0 kn, but an unknown 3.0 kn sample sits in the run.
        val series = ready(listOf(v(0, 1.0, 135.0), v(1, 2.0, 135.0), unknown(2, 3.0), v(3, 1.5, 135.0), v(4, 1.0, 135.0)))
        assertTrue(series.events.none { it.kind == CurrentEventKind.MAX_FLOOD })
        // A slower bearingless sample leaves the peak standing.
        val slower = ready(listOf(v(0, 1.0, 135.0), v(1, 2.0, 135.0), unknown(2, 1.2), v(3, 1.5, 135.0), v(4, 1.0, 135.0)))
        assertEquals(listOf(t(1)), slower.events.filter { it.kind == CurrentEventKind.MAX_FLOOD }.map { it.time })
    }

    @Test fun aPeakBeforeAFasterBearinglessSampleAtTheBlockEndIsOmitted() {
        val series = ready(listOf(v(0, 1.0, 135.0), v(1, 2.0, 135.0), v(2, 1.5, 135.0), unknown(3, 3.0)))
        assertTrue(series.events.none { it.kind == CurrentEventKind.MAX_FLOOD })
        val first = ready(listOf(unknown(0, 3.0), v(1, 1.5, 135.0), v(2, 2.0, 135.0), v(3, 1.0, 135.0)))
        assertTrue(first.events.none { it.kind == CurrentEventKind.MAX_FLOOD })
    }

    @Test fun aRotatingCurrentHasNoSlackOrWindow() {
        // 2 kn turning clockwise through the channel: its axis share changes sign between 150° and 240°.
        val series = ready(listOf(v(0, 2.0, 60.0), v(1, 2.0, 150.0), v(2, 2.0, 240.0), v(3, 2.0, 330.0)))
        assertTrue(series.slacks().isEmpty())
        assertTrue(series.windows(0.5, java.time.Duration.ofMinutes(15)).isEmpty())
    }

    @Test fun officialReversalsWithBearingsADegreeOffReciprocalAreSlack() {
        // IWLS wcsp1/wcdp1 for 2026-11-28: Sechelt Rapids 20:00–20:30 (flood 135°) and Arran Rapids 08:00–08:30 (flood 60°),
        // whose reversals swing 135° to 314° and 239° to 60°.
        fun reversal(axis: Double, vararg samples: Pair<Double, Double>) = samples.mapIndexed { i, (speed, direction) ->
            vectorPoint(t(i), speed, direction, axis, axis + 180)
        }.let { (BoundedPredictions.current(id, TimeSpan(t(0), t(samples.size - 1)), it, axis, axis + 180) as PredictionResult.Ready).series as PredictionSeries.Current }
        val sechelt = reversal(135.0, 1.347 to 135.0, 0.117 to 314.0, 1.551 to 314.0)
        assertEquals(1, sechelt.slacks().size)
        assertEquals(CurrentState.SLACK, sechelt.readingAt(sechelt.slacks().single())?.state)
        val arran = reversal(60.0, 2.2 to 240.0, 0.482 to 239.0, 1.378 to 60.0)
        assertEquals(1, arran.slacks().size)
        assertEquals(CurrentState.SLACK, arran.readingAt(arran.slacks().single())?.state)
    }

    @Test fun axisOnlyBlocksKeepTheirSlacks() {
        // A block saved before vectors were kept: signed axis speeds only.
        val series = ready(listOf(CurrentPoint(t(0), 1.0), CurrentPoint(t(1), -1.0)))
        assertEquals(1, series.slacks().size)
    }
}
