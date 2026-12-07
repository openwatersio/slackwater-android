package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.dp
import io.openwaters.almanac.*
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.timeline.moonTiltDegrees
import java.time.*
import kotlin.math.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val AlmanacEarliest = Instant.parse("1950-01-01T00:00:00Z")
private val AlmanacLatest = Instant.parse("2101-01-01T00:00:00Z")

/** Keeps a search window inside the years Almanac covers, so a date near either end still gets what it can. */
internal fun clipToAlmanac(at: Instant): Instant = at.coerceIn(AlmanacEarliest, AlmanacLatest)

internal data class MoonContext(
    val apsides: List<MoonApsis> = emptyList(), val lunar: List<LunarEclipse> = emptyList(), val solar: List<SolarEclipse> = emptyList(),
)

/** The tide the Moon tends toward, as a label and a sentence. [label] is null on a day with nothing to name. */
internal data class MoonTide(val label: Int?, val explanation: Int)

/**
 * Spring at new and full, neap at the quarters, perigean or apogean within two days of the nearer apsis: coastal
 * tides can lag the astronomical event by a day or two. The Moon tile's caption and the Moon sheet both read this.
 */
internal fun moonTide(phase: Int?, apsides: List<MoonApsis>, selected: Instant): MoonTide {
    val apsis = apsides.minByOrNull { Duration.between(it.time, selected).abs() }
        ?.takeIf { Duration.between(it.time, selected).abs() <= Duration.ofDays(2) }?.kind
    val spring = phase == 0 || phase == 4
    val neap = phase == 2 || phase == 6
    return when (apsis) {
        MoonApsisKind.PERIGEE -> when {
            spring -> MoonTide(R.string.panel_perigean_spring, R.string.moon_tide_perigean_spring)
            neap -> MoonTide(R.string.panel_perigean_neap, R.string.moon_tide_perigean_neap)
            else -> MoonTide(R.string.panel_perigean, R.string.moon_tide_perigean)
        }
        MoonApsisKind.APOGEE -> when {
            spring -> MoonTide(R.string.panel_apogean_spring, R.string.moon_tide_apogean_spring)
            neap -> MoonTide(R.string.panel_apogean_neap, R.string.moon_tide_apogean_neap)
            else -> MoonTide(R.string.panel_apogean, R.string.moon_tide_apogean)
        }
        null -> when {
            spring -> MoonTide(R.string.panel_spring, R.string.moon_tide_spring)
            neap -> MoonTide(R.string.panel_neap, R.string.moon_tide_neap)
            else -> MoonTide(null, R.string.moon_tide_changing)
        }
    }
}

@Composable
internal fun rememberMoonContext(day: LocalDate, zone: ZoneId, observer: Observer): MoonContext {
    return key(day, zone, observer) {
        val result by produceState(MoonContext()) {
            value = withContext(Dispatchers.Default) {
                val start = day.minusDays(1).atStartOfDay(zone).toInstant()
                val end = day.plusDays(2).atStartOfDay(zone).toInstant()
                try {
                    MoonContext(moonApsides(clipToAlmanac(start.minus(Duration.ofDays(2))), clipToAlmanac(end.plus(Duration.ofDays(2)))),
                        lunarEclipses(clipToAlmanac(start), clipToAlmanac(end)).filter {
                            val v = lunarEclipseVisibility(it, observer)
                            val c = v.contactsVisible
                            v.visibleAtPeak || c.p1 || c.p4 || listOf(c.u1, c.u2, c.u3, c.u4).any { contact -> contact == true }
                        }, solarEclipses(clipToAlmanac(start), clipToAlmanac(end), observer))
                } catch (_: AlmanacOutOfRangeException) { MoonContext() }
            }
        }
        result
    }
}

@Composable
internal fun MoonDisc(time: Instant, observer: Observer, moon: MoonIllumination, eclipse: String?) {
    val tilt = remember(time.epochSecond / 60, observer) { moonTiltDegrees(time, observer) }
    Canvas(Modifier.size(30.dp)) {
        val radius = size.minDimension / 2
        drawCircle(Color(0xFF374254), radius)
        val path = Path()
        for (step in 0..64) {
            val y = step / 32f - 1f
            val x = sqrt(max(0f, 1 - y * y))
            if (step == 0) path.moveTo(center.x, 0f)
            else path.lineTo(center.x + radius * x, center.y + radius * y)
        }
        for (step in 64 downTo 0) {
            val y = step / 32f - 1f
            val x = sqrt(max(0f, 1 - y * y)) * (1 - 2 * moon.fraction).toFloat()
            path.lineTo(center.x + radius * x, center.y + radius * y)
        }
        path.close()
        rotate(tilt.toFloat()) {
            drawPath(path, if (eclipse == null) Color(0xFFEFE4CC) else Color(0xFFAD7356))
        }
    }
}
