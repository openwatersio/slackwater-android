package io.openwaters.slackwater.android.core.timeline

import io.openwaters.almanac.Planet
import java.time.Instant
import java.time.ZoneId
import io.openwaters.slackwater.android.core.station.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SkyPlanetTest {
    @Test fun fridayHarborDawnMatchesIosCrescentFixture() {
        val dawn = Instant.parse("2026-12-04T15:30:00Z")
        val station = StationIdentity(StationId("noaa/9449880"), "Friday Harbor", "", 48.545, -123.013, StationKind.Tide)
        val window = TimelineWindow(dawn.minusSeconds(21600), dawn.plusSeconds(21600))
        val days = runBlocking { timelineDays(station, ZoneId.of("America/Los_Angeles"), window) }
        val scene = SkyScene(station.latitude, station.longitude, window.start, window.end, days)
        val frame = scene.frame(dawn)!!
        assertTrue(frame.moon.hold)
        assertTrue(scene.frame(dawn, showPlanets = false)!!.planets.isEmpty())
        assertTrue(scene.frame(dawn.plusSeconds(10800))!!.planets.isEmpty())
        val venus = frame.planets.single { it.id == Planet.VENUS }
        val mark = venus.mark(390f, 186f, frame.moon)!!
        assertTrue(frame.moon.altitude > 0 && frame.phase < 0.5)
        assertTrue(mark.opacity > 0.6 && frame.planets.none { it.id == Planet.MARS })
        assertTrue(mark.x < frame.moon.centerX(390f, 11f) - 11)
    }

    @Test fun contrastCombinesAllFourFactors() {
        assertEquals(0.125, planetOpacity(-2.0, 4.0, 10.0, -5.0), 1e-9)
        assertEquals(0.0, planetOpacity(0.0, 45.0, 90.0, -5.0), 0.0)
    }

    @Test fun opposingDirectionsFadeAndDistantPointsKeepStarCoordinates() {
        val moon = SkyBody(0.5, 10.0, azimuth = 180.0)
        val planet = SkyPlanet(Planet.MARS, SkyBody(0.8, 10.0, azimuth = 149.5), 1.0, 1.0)
        assertNull(planet.mark(390f, 186f, moon))
        val far = planet.copy(body = planet.body.copy(azimuth = 100.0)).mark(390f, 186f, moon)!!
        assertEquals(312f, far.x, 0.001f)
        assertEquals(156f, far.y, 0.001f)
    }

    @Test fun lowPlanetClearsThePlotOverlap() {
        val low = SkyPlanet(Planet.JUPITER, SkyBody(0.5, 4.0), -2.0, 0.5)
        assertNull(low.mark(390f, 186f, SkyBody(0.0, -20.0)))
    }
}
