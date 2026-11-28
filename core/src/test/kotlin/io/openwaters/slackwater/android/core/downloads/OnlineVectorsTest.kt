package io.openwaters.slackwater.android.core.downloads

import java.time.Instant
import kotlin.math.PI
import kotlin.math.cos
import org.junit.Assert.assertEquals
import org.junit.Test

class OnlineVectorsTest {
    private val t = Instant.parse("2026-11-28T00:00:00Z")

    @Test fun aSetADegreeOffAReciprocalBearingLiesOnTheAxis() {
        assertEquals(-0.117, vectorPoint(t, 0.117, 314.0, 135.0, 315.0).speedKnots, 0.0)
        assertEquals(315.0, vectorPoint(t, 0.117, 314.0, 135.0, 315.0).directionDegrees!!, 0.0)
        // Nakwakto Rapids floods at 355° and ebbs at 175°, across north.
        assertEquals(1.0, vectorPoint(t, 1.0, 354.0, 355.0, 175.0).speedKnots, 0.0)
        assertEquals(-1.0, vectorPoint(t, 1.0, 174.0, 355.0, 175.0).speedKnots, 0.0)
    }

    @Test fun anEbbNotReciprocalToTheFloodStillProjectsOntoTheFloodLine() {
        // Dodd Narrows: flood 355°, ebb 155°. The snap moves the set by at most 1°, never the axis value by more.
        fun axis(direction: Double) = 2.0 * cos((direction - 355.0) * PI / 180)
        assertEquals(axis(155.0), vectorPoint(t, 2.0, 155.0, 355.0, 155.0).speedKnots, 1e-12)
        assertEquals(axis(155.0), vectorPoint(t, 2.0, 156.0, 355.0, 155.0).speedKnots, 1e-12)
        assertEquals(axis(157.0), vectorPoint(t, 2.0, 157.0, 355.0, 155.0).speedKnots, 1e-12)
        assertEquals(157.0, vectorPoint(t, 2.0, 157.0, 355.0, 155.0).directionDegrees!!, 0.0)
    }
}
