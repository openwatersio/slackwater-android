package io.openwaters.slackwater.android.detail

import io.openwaters.almanac.MoonApsis
import io.openwaters.almanac.MoonApsisKind
import io.openwaters.slackwater.android.R
import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class MoonTideTest {
    private val at = Instant.parse("2026-11-24T12:00:00Z")
    private fun apsis(kind: MoonApsisKind, days: Long) = MoonApsis(at.plus(Duration.ofDays(days)), kind, 0.0)

    @Test fun phaseAloneNamesSpringAndNeap() {
        assertEquals(MoonTide(R.string.panel_spring, R.string.moon_tide_spring), moonTide(4, emptyList(), at))
        assertEquals(MoonTide(R.string.panel_neap, R.string.moon_tide_neap), moonTide(2, emptyList(), at))
        assertEquals(MoonTide(null, R.string.moon_tide_changing), moonTide(3, emptyList(), at))
    }

    @Test fun theNearerApsisWithinTwoDaysDecides() {
        val apsides = listOf(apsis(MoonApsisKind.PERIGEE, -2), apsis(MoonApsisKind.APOGEE, 1))
        assertEquals(MoonTide(R.string.panel_apogean_spring, R.string.moon_tide_apogean_spring), moonTide(0, apsides, at))
        assertEquals(MoonTide(R.string.panel_perigean, R.string.moon_tide_perigean), moonTide(1, listOf(apsis(MoonApsisKind.PERIGEE, 2)), at))
        assertEquals(MoonTide(R.string.panel_neap, R.string.moon_tide_neap), moonTide(6, listOf(apsis(MoonApsisKind.PERIGEE, 3)), at))
    }
}
