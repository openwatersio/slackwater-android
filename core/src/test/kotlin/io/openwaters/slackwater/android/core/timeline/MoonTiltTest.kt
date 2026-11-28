package io.openwaters.slackwater.android.core.timeline

import io.openwaters.almanac.Observer
import io.openwaters.almanac.moonAltAz
import io.openwaters.almanac.sunAltAz
import java.time.Instant
import kotlin.math.*
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Scrubber §14: the Moon is drawn as seen. The screen rotation that turns a disc lit from the right so its bright
 * limb points the way the real Moon's does, checked against the Sun's direction from both bodies' altitude and
 * azimuth, as the iOS reference checks it.
 */
class MoonTiltTest {
    private val victoria = Observer(48.4284, -123.3656)
    private val sydney = Observer(-33.8688, 151.2093)
    private fun gap(a: Double, b: Double) = abs(atan2(sin(a - b), cos(a - b)))

    @Test fun aWaxingCrescentAfterSunsetIsLitFromBelowOnTheSunsSide() {
        // Low in the west after sunset: lower right from Victoria, lower left from Sydney. Screen y runs down.
        val north = Math.toRadians(moonTiltDegrees(Instant.parse("2026-10-15T02:00:00Z"), victoria))
        assertTrue("Victoria lit on the right", cos(north) > 0)
        assertTrue("Victoria lit from below", sin(north) > 0)
        val south = Math.toRadians(moonTiltDegrees(Instant.parse("2026-10-14T09:00:00Z"), sydney))
        assertTrue("Sydney lit on the left", cos(south) < 0)
        assertTrue("Sydney lit from below", sin(south) > 0)
    }

    @Test fun theLitLimbPointsAtTheSun() {
        for ((time, site) in listOf("2026-10-15T02:00:00Z" to victoria, "2026-10-19T01:17:00Z" to victoria,
            "2026-10-21T06:00:00Z" to victoria, "2026-10-28T12:00:00Z" to victoria, "2026-11-02T15:00:00Z" to victoria,
            "2026-10-14T09:00:00Z" to sydney, "2026-10-21T12:00:00Z" to sydney, "2026-11-02T19:00:00Z" to sydney)) {
            val at = Instant.parse(time)
            val sun = sunAltAz(at, site)
            val moon = moonAltAz(at, site)
            val sunAlt = Math.toRadians(sun.altDeg)
            val moonAlt = Math.toRadians(moon.altDeg)
            val deltaAz = Math.toRadians(sun.azDeg - moon.azDeg)
            // Facing the Moon, a larger azimuth is to the right.
            val right = cos(sunAlt) * sin(deltaAz)
            val up = sin(sunAlt) * cos(moonAlt) - cos(sunAlt) * sin(moonAlt) * cos(deltaAz)
            val toSun = atan2(-up, right)
            val tilt = Math.toRadians(moonTiltDegrees(at, site))
            assertTrue("$time: ${Math.toDegrees(tilt)} vs ${Math.toDegrees(toSun)}", gap(tilt, toSun) < Math.toRadians(2.0))
        }
    }
}
