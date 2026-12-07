package io.openwaters.slackwater.android.detail

import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.openwaters.almanac.*
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.planning.SunWindows
import io.openwaters.slackwater.android.core.station.StationIdentity
import java.text.NumberFormat
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val Foam = SheetInk.Foam

/** The sheet's moments in the order of a day, as iOS `SunMoment` lists them. */
internal enum class SunMoment { ASTRO_DAWN, NAUTICAL_DAWN, MORNING_BLUE_START, CIVIL_DAWN, MORNING_BLUE_END, RISE, MORNING_GOLDEN_END,
    TRANSIT, EVENING_GOLDEN_START, SET, EVENING_BLUE_START, CIVIL_DUSK, EVENING_BLUE_END, NAUTICAL_DUSK, ASTRO_DUSK;

    val tag get() = "sun-event-" + name.lowercase().split('_').let { it.first() + it.drop(1).joinToString("") { w -> w.replaceFirstChar(Char::uppercase) } }
}

private val nine = mapOf(
    SunEventKind.ASTRO_DAWN to SunMoment.ASTRO_DAWN, SunEventKind.NAUTICAL_DAWN to SunMoment.NAUTICAL_DAWN,
    SunEventKind.CIVIL_DAWN to SunMoment.CIVIL_DAWN, SunEventKind.RISE to SunMoment.RISE, SunEventKind.TRANSIT to SunMoment.TRANSIT,
    SunEventKind.SET to SunMoment.SET, SunEventKind.CIVIL_DUSK to SunMoment.CIVIL_DUSK,
    SunEventKind.NAUTICAL_DUSK to SunMoment.NAUTICAL_DUSK, SunEventKind.ASTRO_DUSK to SunMoment.ASTRO_DUSK,
)

/** The golden- and blue-hour edges: the altitude each window turns at, and the moment it is when rising and falling. */
private val edges = listOf(
    Triple(SunWindows.GOLDEN_TOP_DEG, SunMoment.MORNING_GOLDEN_END, SunMoment.EVENING_GOLDEN_START),
    Triple(SunWindows.BLUE_TOP_DEG, SunMoment.MORNING_BLUE_END, SunMoment.EVENING_BLUE_START),
    Triple(SunWindows.BLUE_BOTTOM_DEG, SunMoment.MORNING_BLUE_START, SunMoment.EVENING_BLUE_END),
)

/**
 * The Sun's local day at a station: each moment's first time that day, as iOS `SunDayFacts` keeps it. A day that runs
 * past either end of Almanac's years is searched only over the part inside them, and is [partial]; a day wholly outside
 * them throws [AlmanacOutOfRangeException].
 */
internal class SunDayFacts(val start: Instant, val end: Instant, val times: Map<SunMoment, Instant>, val partial: Boolean = false) {
    /**
     * Almanac's nine events always, a missing one reading "—" after the rest; a golden- or blue-hour edge only on a day
     * it happens. On a [partial] day a missing event may lie in the part that was not searched, so it has no row.
     */
    val ordered: List<SunMoment> get() = SunMoment.entries.filter { it in times || (!partial && it in nine.values) }.sortedBy { times[it] ?: end }

    /** Sunrise to sunset, or, where the Sun sets before it rises, the day less the night between. */
    val daylight: Duration? get() {
        val rise = times[SunMoment.RISE] ?: return null
        val set = times[SunMoment.SET] ?: return null
        val span = Duration.between(rise, set)
        return if (span.isNegative) Duration.between(start, end).plus(span) else span
    }

    companion object {
        fun at(selected: Instant, zone: ZoneId, observer: Observer): SunDayFacts {
            val day = selected.atZone(zone).toLocalDate()
            val start = day.atStartOfDay(zone).toInstant()
            val end = day.plusDays(1).atStartOfDay(zone).toInstant()
            val from = clipToAlmanac(start)
            val to = clipToAlmanac(end)
            if (from >= to) throw AlmanacOutOfRangeException("$day at $zone is outside Almanac's years")
            val times = mutableMapOf<SunMoment, Instant>()
            for (event in sunEvents(from, to, observer)) times.putIfAbsent(nine.getValue(event.kind), event.time)
            for ((altitude, rising, falling) in edges) for (edge in sunAltitudeEvents(from, to, observer, altitude)) {
                times.putIfAbsent(if (edge.kind == AltitudeEventKind.RISING) rising else falling, edge.time)
            }
            return SunDayFacts(start, end, times, partial = from != start || to != end)
        }
    }
}

/** Where Earth is on its orbit: the distance now, the nearest perihelion and aphelion, and its angle between them. */
internal class SunOrbitFacts(val distanceKm: Double, val perihelion: EarthApsis, val aphelion: EarthApsis, val angle: Double) {
    companion object {
        fun at(selected: Instant): SunOrbitFacts? {
            val distanceKm = sunPosition(selected).distanceAu * 149_597_870.7
            val year = selected.atZone(ZoneOffset.UTC).year
            val from = LocalDate.of(max(1950, year - 1), 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant()
            val to = LocalDate.of(min(2101, year + 2), 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant()
            val events = earthApsides(from, to)
            if (events.size < 2) return null
            val nearest = events.sortedBy { Duration.between(it.time, selected).abs() }
            val near = nearest.firstOrNull { it.kind == EarthApsisKind.PERIHELION } ?: return null
            val far = nearest.firstOrNull { it.kind == EarthApsisKind.APHELION } ?: return null
            val before = events.lastOrNull { it.time <= selected } ?: events.first()
            val after = events.firstOrNull { it.time > before.time } ?: events.last()
            val start = if (before.time == after.time) events[events.size - 2] else before
            // Interpolated between Almanac's extrema on the schematic, so each date lands on its marker.
            // Past the last apsis Almanac can find, as late in 2100, the fraction runs on beyond 1: the angle carries on
            // round the orbit toward the next apsis, and is wrapped to one turn.
            val fraction = Duration.between(start.time, selected).toMillis().toDouble() / Duration.between(start.time, after.time).toMillis()
            return SunOrbitFacts(distanceKm, near, far, ((if (start.kind == EarthApsisKind.PERIHELION) 0.0 else PI) + fraction * PI).mod(2 * PI))
        }
    }
}

/** A sunrise or sunset either side of the selected time, from the loaded timeline. */
internal data class SunEventLink(val time: Instant, val isRise: Boolean)

private data class SunSheetFacts(val day: SunDayFacts?, val orbit: SunOrbitFacts?)

/**
 * Detail §8.3 and iOS `SunDetailSheet`: the Sun sheet below its title. The date, the sunrise or sunset either side,
 * Earth's distance on a drawn orbit, then every moment of the day, each a button that moves the timeline to its time,
 * with the daylight it adds up to. [now] is the page's session clock, which names Today and Tomorrow. A part Almanac
 * cannot compute is left out on its own; the moments' place says so when the day cannot be.
 */
@Composable
internal fun SunSheet(
    selected: Instant, now: Instant, station: StationIdentity, zone: ZoneId, previous: SunEventLink?, next: SunEventLink?,
    onJump: (Instant) -> Unit,
) {
    val locale = LocalConfiguration.current.locales[0]
    val observer = remember(station) { Observer(station.latitude, station.longitude) }
    val text = remember(locale, zone, selected) { SheetDates(locale, zone, selected) }
    Text(text.full(selected), Modifier.testTag("sun-date"), style = MaterialTheme.typography.titleMedium)
    val facts by key(selected, observer, zone) {
        produceState<SunSheetFacts?>(null) {
            value = withContext(Dispatchers.Default) {
                SunSheetFacts(
                    day = try { SunDayFacts.at(selected, zone, observer) } catch (_: AlmanacOutOfRangeException) { null },
                    orbit = try { SunOrbitFacts.at(selected) } catch (_: AlmanacOutOfRangeException) { null },
                )
            }
        }
    }
    val data = facts
    if (data == null) { CircularProgressIndicator(); return }
    val large = LocalConfiguration.current.fontScale >= 1.5f
    if (previous != null || next != null) {
        val links: @Composable (Modifier) -> Unit = { modifier ->
            previous?.let { EventLink(it, previous = true, text, zone, now, modifier, onJump) }
            next?.let { EventLink(it, previous = false, text, zone, now, modifier, onJump) }
        }
        if (large) Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { links(Modifier.fillMaxWidth()) }
        else Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { links(Modifier.weight(1f)) }
    }
    data.orbit?.let { DistanceCard(it, text, large, onJump) }
    data.day?.let { EventTable(it, text, large, onJump) } ?: Text(stringResource(R.string.sun_unavailable))
    Spacer(Modifier.height(16.dp))
}

@Composable
private fun EventLink(event: SunEventLink, previous: Boolean, text: SheetDates, zone: ZoneId, now: Instant, modifier: Modifier, onJump: (Instant) -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val action = stringResource(R.string.panel_show_time)
    RowCard(modifier.heightIn(min = 48.dp).testTag(if (previous) "sun-previous-event" else "sun-next-event")
        .clickable(onClickLabel = action, role = Role.Button) { onJump(event.time) }) {
        // The card's click merges this text into the one button TalkBack reads.
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                val ink = Foam.copy(alpha = .65f)
                if (previous) Icon(painterResource(R.drawable.ic_arrow_back), null, Modifier.size(14.dp), tint = ink)
                Text(stringResource(if (previous) R.string.detail_timeline_previous else R.string.detail_timeline_next),
                    style = MaterialTheme.typography.labelMedium, color = ink)
                if (!previous) Icon(painterResource(R.drawable.ic_arrow_forward), null, Modifier.size(14.dp), tint = ink)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SunSymbol(if (event.isRise) Symbol.SUNRISE else Symbol.SUNSET, SheetInk.Sunrise, Modifier.size(18.dp))
                Text(stringResource(if (event.isRise) R.string.panel_rise else R.string.panel_set),
                    style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = SheetInk.Sunrise)
            }
            Text(relativeDay(event.time, zone, now, locale), style = MaterialTheme.typography.labelMedium)
            Text(text.clock(event.time), style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** Today, Tomorrow or Yesterday against the session's [now] in [zone], else the short weekday. */
@Composable
private fun relativeDay(at: Instant, zone: ZoneId, now: Instant, locale: Locale): String {
    val day = at.atZone(zone).toLocalDate()
    val today = now.atZone(zone).toLocalDate()
    return when (day) {
        today -> stringResource(R.string.panel_today)
        today.plusDays(1) -> stringResource(R.string.panel_tomorrow)
        today.minusDays(1) -> stringResource(R.string.panel_yesterday)
        else -> DateTimeFormatter.ofPattern("EEE", locale).format(day)
    }
}

private fun distance(km: Double, locale: Locale) = NumberFormat.getIntegerInstance(locale).format((km / 10_000).roundToLong() * 10_000) + " km"

/**
 * Distance from Earth, and the orbit that explains it, drawn as the Moon's is: the eccentricity at 0.35 and the
 * ellipse squashed as if seen at an angle, since the real 0.017 reads as a circle. The kilometres are Almanac's,
 * rounded to 10,000 as iOS prints them.
 */
@Composable
private fun DistanceCard(facts: SunOrbitFacts, text: SheetDates, large: Boolean, onJump: (Instant) -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    RowCard(Modifier.testTag("sun-distance")) {
        val padded = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp).semantics(mergeDescendants = true) {}
        val label = stringResource(R.string.moon_distance)
        val km = distance(facts.distanceKm, locale)
        if (large) Column(padded, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MonoLabel(label)
            Text(km, style = MaterialTheme.typography.bodyMedium)
        } else Row(padded, verticalAlignment = Alignment.CenterVertically) {
            MonoLabel(label, modifier = Modifier.weight(1f))
            Text(km, style = MaterialTheme.typography.bodyMedium)
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val width = maxWidth.value
            val e = .35
            val squash = .42f
            val a = min(max((width - 116) / 2, 30f), 140f)
            val b = a * sqrt(1 - e * e).toFloat()
            val cy = 16 + b * squash
            val focusX = width / 2 + a * e.toFloat()
            fun place(v: Double): Offset {
                val r = a * (1 - e * e) / (1 + e * cos(v))
                return Offset(focusX + (r * cos(v)).toFloat(), cy + (r * sin(v)).toFloat() * squash)
            }
            val near = place(0.0)
            val far = place(PI)
            val earth = place(facts.angle)
            Column {
                Canvas(Modifier.fillMaxWidth().height((cy + b * squash + 10).dp).testTag("sun-orbit")) {
                    val unit = 1.dp.toPx()
                    fun Offset.px() = Offset(x * unit, y * unit)
                    val orbit = Path()
                    for (step in 0..180) {
                        val point = place(step * PI / 90).px()
                        if (step == 0) orbit.moveTo(point.x, point.y) else orbit.lineTo(point.x, point.y)
                    }
                    orbit.close()
                    drawPath(orbit, Foam.copy(alpha = .22f), style = Stroke(unit, pathEffect = PathEffect.dashPathEffect(floatArrayOf(2 * unit, 4 * unit))))
                    val sun = Offset(focusX, cy).px()
                    drawLine(SheetInk.Steel.copy(alpha = .45f), sun, earth.px(), unit, pathEffect = PathEffect.dashPathEffect(floatArrayOf(unit, 3 * unit)))
                    drawCircle(Brush.radialGradient(listOf(SheetInk.Sun.copy(alpha = .4f), Color.Transparent), sun, 17 * unit), 17 * unit, sun)
                    drawCircle(SheetInk.Sun, 9 * unit, sun)
                    drawCircle(Foam.copy(alpha = .75f), 2.5f * unit, near.px())
                    drawCircle(Foam.copy(alpha = .75f), 2.5f * unit, far.px())
                    drawCircle(SheetInk.Flood, 6.5f * unit, earth.px())
                    drawCircle(Foam.copy(alpha = .3f), 6.5f * unit, earth.px(), style = Stroke(.75f * unit))
                }
                val aphelion = stringResource(R.string.panel_aphelion)
                val perihelion = stringResource(R.string.panel_perihelion)
                // Side by side only while the two 112 dp labels clear each other; otherwise stacked, as at large text.
                if (large || near.x - far.x < 120) Column(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    ApsisLabel(facts.aphelion, aphelion, text, Alignment.Start, Modifier.fillMaxWidth(), onJump)
                    ApsisLabel(facts.perihelion, perihelion, text, Alignment.Start, Modifier.fillMaxWidth(), onJump)
                } else OrbitEndLabels(listOf(far.x, near.x)) {
                    ApsisLabel(facts.aphelion, aphelion, text, Alignment.CenterHorizontally, Modifier.width(112.dp), onJump)
                    ApsisLabel(facts.perihelion, perihelion, text, Alignment.CenterHorizontally, Modifier.width(112.dp), onJump)
                }
            }
        }
        Text(stringResource(R.string.sun_orbit_caption), Modifier.padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 12.dp),
            style = MaterialTheme.typography.labelSmall, color = Foam.copy(alpha = .5f))
    }
}

@Composable
private fun ApsisLabel(apsis: EarthApsis, label: String, text: SheetDates, align: Alignment.Horizontal, modifier: Modifier, onJump: (Instant) -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val action = stringResource(R.string.panel_show_time)
    val date = text.day(apsis.time)
    val km = distance(apsis.distanceKm, locale)
    Column(modifier.heightIn(min = 58.dp).testTag(if (apsis.kind == EarthApsisKind.PERIHELION) "sun-perihelion" else "sun-aphelion")
        .clickable(onClickLabel = action, role = Role.Button) { onJump(apsis.time) }
        .clearAndSetSemantics { contentDescription = "$label, $date, $km" },
        horizontalAlignment = align, verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = Foam.copy(alpha = .55f))
        Text(date, style = MaterialTheme.typography.labelSmall)
        Text(km, style = MaterialTheme.typography.labelSmall, color = Foam.copy(alpha = .55f))
    }
}

private enum class Symbol { SPARKLES, MOON_STARS, MOON_HAZE, SUN_HORIZON, SUNRISE, SUN_HAZE, SUN_MAX, SUNSET }

private data class MomentLook(val label: Int, val explanation: Int, val symbol: Symbol, val ink: Color)

private fun look(moment: SunMoment): MomentLook = when (moment) {
    SunMoment.ASTRO_DAWN -> MomentLook(R.string.panel_astro_dawn, R.string.sun_def_astro_dawn, Symbol.SPARKLES, SheetInk.Sunrise)
    SunMoment.NAUTICAL_DAWN -> MomentLook(R.string.panel_naut_dawn, R.string.sun_def_naut_dawn, Symbol.MOON_STARS, SheetInk.Sunrise)
    SunMoment.MORNING_BLUE_START -> MomentLook(R.string.panel_blue_start, R.string.sun_def_blue, Symbol.MOON_HAZE, SheetInk.GraphLine)
    SunMoment.CIVIL_DAWN -> MomentLook(R.string.panel_civil_dawn, R.string.sun_def_civil_dawn, Symbol.SUN_HORIZON, SheetInk.Sunrise)
    SunMoment.MORNING_BLUE_END -> MomentLook(R.string.panel_blue_end, R.string.sun_def_blue, Symbol.MOON_HAZE, SheetInk.GraphLine)
    SunMoment.RISE -> MomentLook(R.string.panel_rise, R.string.sun_def_rise, Symbol.SUNRISE, SheetInk.Sunrise)
    SunMoment.MORNING_GOLDEN_END -> MomentLook(R.string.panel_golden_end, R.string.sun_def_golden, Symbol.SUN_HAZE, SheetInk.Sun)
    SunMoment.TRANSIT -> MomentLook(R.string.panel_noon, R.string.sun_def_noon, Symbol.SUN_MAX, SheetInk.Sun)
    SunMoment.EVENING_GOLDEN_START -> MomentLook(R.string.panel_golden_start, R.string.sun_def_golden, Symbol.SUN_HAZE, SheetInk.Sun)
    SunMoment.SET -> MomentLook(R.string.panel_set, R.string.sun_def_set, Symbol.SUNSET, SheetInk.Sunrise)
    SunMoment.EVENING_BLUE_START -> MomentLook(R.string.panel_blue_start, R.string.sun_def_blue, Symbol.MOON_HAZE, SheetInk.GraphLine)
    SunMoment.CIVIL_DUSK -> MomentLook(R.string.panel_civil_dusk, R.string.sun_def_civil_dusk, Symbol.SUN_HORIZON, SheetInk.Sunrise)
    SunMoment.EVENING_BLUE_END -> MomentLook(R.string.panel_blue_end, R.string.sun_def_blue, Symbol.MOON_HAZE, SheetInk.GraphLine)
    SunMoment.NAUTICAL_DUSK -> MomentLook(R.string.panel_naut_dusk, R.string.sun_def_naut_dusk, Symbol.MOON_STARS, SheetInk.Sunrise)
    SunMoment.ASTRO_DUSK -> MomentLook(R.string.panel_astro_dusk, R.string.sun_def_astro_dusk, Symbol.SPARKLES, SheetInk.Sunrise)
}

/** Hours and minutes, abbreviated as the locale writes them, dropping a zero unit. */
private fun daylightText(span: Duration, locale: Locale): String {
    val minutes = (span.seconds + 30) / 60
    val parts = listOfNotNull(
        (minutes / 60).takeIf { it > 0 }?.let { Measure(it, MeasureUnit.HOUR) },
        (minutes % 60).takeIf { it > 0 || minutes == 0L }?.let { Measure(it, MeasureUnit.MINUTE) },
    )
    return MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT).formatMeasures(*parts.toTypedArray())
}

@Composable
private fun EventTable(facts: SunDayFacts, text: SheetDates, large: Boolean, onJump: (Instant) -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    var explaining by remember { mutableStateOf<SunMoment?>(null) }
    RowCard {
        Column(Modifier.padding(vertical = 8.dp)) {
            for (moment in facts.ordered) EventRow(moment, facts.times[moment], text, large, { explaining = moment }, onJump)
            // A partial day's span may be cut short, so it has no total rather than a "—" that says the Sun never set.
            if (!facts.partial || facts.daylight != null) {
                RowDivider()
                Row(Modifier.fillMaxWidth().testTag("sun-daylight").semantics(mergeDescendants = true) {}
                    .padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.sun_daylight), Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                    Text(facts.daylight?.let { daylightText(it, locale) } ?: "—", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
    explaining?.let { moment ->
        val look = look(moment)
        AlertDialog(onDismissRequest = { explaining = null }, modifier = Modifier.testTag("sun-explanation"),
            title = { Text(stringResource(look.label)) }, text = { Text(stringResource(look.explanation)) },
            confirmButton = { TextButton(onClick = { explaining = null }) { Text(stringResource(android.R.string.ok)) } })
    }
}

/**
 * One moment: its symbol and name, then its explanation's ⓘ, its time in its ink and a chevron. A row with a time is a
 * button that moves the timeline there; the ⓘ is its own button, so asking never jumps.
 */
@Composable
private fun EventRow(moment: SunMoment, time: Instant?, text: SheetDates, large: Boolean, onExplain: () -> Unit, onJump: (Instant) -> Unit) {
    val look = look(moment)
    val label = stringResource(look.label)
    val action = stringResource(R.string.panel_show_time)
    val row = Modifier.fillMaxWidth().testTag(moment.tag)
        .then(if (time != null) Modifier.clickable(onClickLabel = action, role = Role.Button) { onJump(time) }
            else Modifier.semantics(mergeDescendants = true) {})
        .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp)
    val name: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SunSymbol(look.symbol, look.ink, Modifier.size(24.dp))
            Text(label, style = MaterialTheme.typography.bodyMedium)
        }
    }
    val value: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val description = stringResource(R.string.panel_explain, label)
            IconButton(onClick = onExplain, Modifier.testTag("sun-info-" + moment.tag.removePrefix("sun-event-"))
                .semantics { contentDescription = description }) {
                InfoMark(Foam.copy(alpha = .5f))
            }
            Text(time?.let(text::clock) ?: "—", style = MaterialTheme.typography.bodyMedium, color = look.ink)
            Box(Modifier.width(16.dp), contentAlignment = Alignment.CenterEnd) {
                if (time != null) Text("›", Modifier.clearAndSetSemantics { }, color = Foam.copy(alpha = .5f), style = MaterialTheme.typography.titleMedium)
            }
        }
    }
    if (large) Column(row, verticalArrangement = Arrangement.spacedBy(2.dp)) { name(); value() }
    else Row(row, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { name() }
        value()
    }
}

@Composable
private fun InfoMark(ink: Color) {
    Canvas(Modifier.size(18.dp)) {
        val unit = 1.dp.toPx()
        drawCircle(ink, 8 * unit, style = Stroke(1.2f * unit))
        drawCircle(ink, 1.1f * unit, center + Offset(0f, -3.6f * unit))
        drawLine(ink, center + Offset(0f, -1f * unit), center + Offset(0f, 4.2f * unit), 1.5f * unit, StrokeCap.Round)
    }
}

/** The row's symbol, drawn in the spirit of the SF Symbol iOS shows for the same moment. */
@Composable
private fun SunSymbol(symbol: Symbol, ink: Color, modifier: Modifier) {
    Canvas(modifier) {
        val u = size.minDimension / 24f
        fun at(x: Float, y: Float) = Offset(x * u, y * u)
        fun sparkle(x: Float, y: Float, r: Float) = drawPath(Path().apply {
            moveTo(x * u, (y - r) * u); quadraticTo(x * u, y * u, (x + r) * u, y * u); quadraticTo(x * u, y * u, x * u, (y + r) * u)
            quadraticTo(x * u, y * u, (x - r) * u, y * u); quadraticTo(x * u, y * u, x * u, (y - r) * u); close()
        }, ink)
        fun crescent(x: Float, y: Float, r: Float) {
            val path = Path().apply {
                addOval(androidx.compose.ui.geometry.Rect(at(x, y), r * u))
            }
            val bite = Path().apply { addOval(androidx.compose.ui.geometry.Rect(at(x + r * .55f, y - r * .35f), r * .85f * u)) }
            drawPath(Path.combine(androidx.compose.ui.graphics.PathOperation.Difference, path, bite), ink)
        }
        fun rays(c: Offset, inner: Float, outer: Float, from: Int, to: Int) {
            for (i in from..to) {
                val angle = i * PI / 4
                drawLine(ink, c + Offset((cos(angle) * inner * u).toFloat(), (-sin(angle) * inner * u).toFloat()),
                    c + Offset((cos(angle) * outer * u).toFloat(), (-sin(angle) * outer * u).toFloat()), 1.6f * u, StrokeCap.Round)
            }
        }
        fun horizon(y: Float) = drawLine(ink, at(2f, y), at(22f, y), 1.6f * u, StrokeCap.Round)
        fun haze(y: Float) {
            drawLine(ink, at(4f, y), at(20f, y), 1.6f * u, StrokeCap.Round)
            drawLine(ink, at(7f, y + 3.5f), at(17f, y + 3.5f), 1.6f * u, StrokeCap.Round)
        }
        fun halfSun(y: Float) = clipRect(bottom = y * u) {
            drawCircle(ink, 5 * u, at(12f, y))
        }
        when (symbol) {
            Symbol.SPARKLES -> { sparkle(9f, 13f, 7f); sparkle(18f, 6f, 4f); sparkle(18.5f, 18.5f, 3f) }
            Symbol.MOON_STARS -> { crescent(10f, 13f, 8f); sparkle(19f, 6f, 3.5f) }
            Symbol.MOON_HAZE -> { crescent(12f, 9f, 7f); haze(17f) }
            Symbol.SUN_HORIZON -> { halfSun(15f); rays(at(12f, 15f), 7.5f, 10f, 0, 4); horizon(17f) }
            Symbol.SUNRISE, Symbol.SUNSET -> {
                halfSun(17f); rays(at(12f, 17f), 7.5f, 10f, 0, 4); horizon(19f)
                val up = symbol == Symbol.SUNRISE
                val tip = if (up) 2f else 7.5f
                val dy = if (up) 2.5f else -2.5f
                drawLine(ink, at(12f, 2f), at(12f, 7.5f), 1.6f * u, StrokeCap.Round)
                drawLine(ink, at(9.5f, tip + dy), at(12f, tip), 1.6f * u, StrokeCap.Round)
                drawLine(ink, at(14.5f, tip + dy), at(12f, tip), 1.6f * u, StrokeCap.Round)
            }
            Symbol.SUN_HAZE -> { drawCircle(ink, 4.5f * u, at(12f, 9f)); rays(at(12f, 9f), 6.5f, 8.5f, 0, 4); haze(17f) }
            Symbol.SUN_MAX -> { drawCircle(ink, 5f * u, at(12f, 12f)); rays(at(12f, 12f), 7.5f, 10.5f, 0, 7) }
        }
    }
}
