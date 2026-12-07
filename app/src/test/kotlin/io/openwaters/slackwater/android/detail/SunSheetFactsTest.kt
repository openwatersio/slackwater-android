package io.openwaters.slackwater.android.detail

import io.openwaters.almanac.AlmanacOutOfRangeException
import io.openwaters.almanac.EarthApsisKind
import io.openwaters.almanac.Observer
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.cos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Detail §8.3: the Sun sheet's day and orbit facts. */
class SunSheetFactsTest {
    private val vancouver = ZoneId.of("America/Vancouver")
    private val observer = Observer(49.1, -123.2)

    @Test fun anOrdinaryDayHasEveryMomentInTheOrderOfTheDay() {
        val facts = SunDayFacts.at(Instant.parse("2026-11-06T20:00:00Z"), vancouver, observer)
        assertEquals(SunMoment.entries, facts.ordered)
        val rise = facts.times.getValue(SunMoment.RISE)
        val set = facts.times.getValue(SunMoment.SET)
        assertEquals(Duration.between(rise, set), facts.daylight)
    }

    @Test fun aPolarDayListsTheNineEventsWithTheMissingOnesLastAndNoDaylight() {
        // Tromsø at midsummer: the Sun never sets or gets near the twilight altitudes.
        val facts = SunDayFacts.at(Instant.parse("2026-06-21T10:00:00Z"), ZoneId.of("Europe/Oslo"), Observer(69.65, 18.96))
        assertNull(facts.daylight)
        val ordered = facts.ordered
        assertEquals(9, ordered.count { it in listOf(SunMoment.ASTRO_DAWN, SunMoment.NAUTICAL_DAWN, SunMoment.CIVIL_DAWN, SunMoment.RISE,
            SunMoment.TRANSIT, SunMoment.SET, SunMoment.CIVIL_DUSK, SunMoment.NAUTICAL_DUSK, SunMoment.ASTRO_DUSK) })
        val timed = ordered.takeWhile { it in facts.times }
        assertTrue("missing moments follow the timed ones", ordered.drop(timed.size).none { it in facts.times })
        assertTrue(SunMoment.TRANSIT in facts.times)
    }

    @Test fun theLastDayAlmanacCoversKeepsTheMomentsInsideItsYears() {
        // Noon on December 31, 2100 in Vancouver: the local day ends eight hours past Almanac's last instant.
        val facts = SunDayFacts.at(Instant.parse("2100-12-31T20:00:00Z"), vancouver, observer)
        assertTrue(facts.partial)
        assertTrue(SunMoment.RISE in facts.times && SunMoment.TRANSIT in facts.times)
        assertTrue(facts.times.values.all { it < Instant.parse("2101-01-01T00:00:00Z") })
        // Sunset falls after Almanac's last instant: it has no row, rather than a "—" that says the Sun never set.
        assertTrue(SunMoment.SET !in facts.times)
        assertEquals(facts.times.keys.sortedBy { facts.times.getValue(it) }, facts.ordered)
        // Earth is drawn near perihelion, early in 2101, beyond the last apsis Almanac can find.
        val orbit = requireNotNull(SunOrbitFacts.at(Instant.parse("2100-12-31T20:00:00Z")))
        assertTrue("Earth near perihelion: ${orbit.angle}", cos(orbit.angle) > 0.9 && orbit.angle in 0.0..2 * PI)
    }

    @Test(expected = AlmanacOutOfRangeException::class)
    fun aDayWhollyOutsideAlmanacsYearsIsUnavailable() {
        SunDayFacts.at(Instant.parse("2200-06-01T20:00:00Z"), vancouver, observer)
    }

    @Test fun theOrbitInterpolatesBetweenTheApsidesEitherSide() {
        val at = Instant.parse("2026-12-07T12:00:00Z")
        val orbit = requireNotNull(SunOrbitFacts.at(at))
        assertEquals(EarthApsisKind.PERIHELION, orbit.perihelion.kind)
        // Early December is past aphelion and short of perihelion: the far half of the drawn orbit, near its end.
        assertTrue("angle ${orbit.angle}", orbit.angle in 1.8 * PI..2 * PI)
        assertTrue(orbit.distanceKm in 147.0e6..148.0e6)
    }
}
