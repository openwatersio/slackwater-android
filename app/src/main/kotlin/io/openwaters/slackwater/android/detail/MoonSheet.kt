package io.openwaters.slackwater.android.detail

import android.text.format.DateFormat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.openwaters.almanac.*
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.timeline.moonTiltDegrees
import java.text.NumberFormat
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val Foam = Color(0xFFE4F0E4)
private val Leaf = Color(0xFF88B868)
private val Steel = Color(0xFF5888A8)
private val Flood = Color(0xFF4A9FD8)
private val Sun = Color(0xFFF0C860)
private val Umbra = Color(0xF06B2A18)
private val UmbraLabel = Color(0xFFD98A66)
private val Night = Color(0xFF05122A)

/** The Moon's look at one instant: its lit fraction and how it stands in this sky. */
private data class MoonLook(val fraction: Double, val waxing: Boolean, val tilt: Double?)

private data class MoonSheetFacts(
    val now: MoonLook,
    /** How much of the Sun the Moon covers here at the selected instant; drawn only while the tile names a solar eclipse. */
    val obscuration: Double?,
    val rise: Instant?, val set: Instant?, val riseLook: MoonLook?, val setLook: MoonLook?,
    val nextFull: Instant?, val nextNew: Instant?, val fullNight: Instant?, val newNight: Instant?,
    val distanceKm: Double, val perigee: Instant?, val apogee: Instant?,
    val lastLunar: LunarEclipse?, val upcoming: List<LunarEclipse>,
    val lastSolar: SolarEclipse?, val nextSolar: SolarEclipse?,
)

private fun look(at: Instant, observer: Observer): MoonLook {
    val illumination = moonIllumination(at)
    return MoonLook(illumination.fraction, illumination.waxing, moonTiltDegrees(at, observer))
}

private fun visible(eclipse: LunarEclipse, observer: Observer): Boolean {
    val v = lunarEclipseVisibility(eclipse, observer)
    val c = v.contactsVisible
    return v.visibleAtPeak || c.p1 || c.p4 || listOf(c.u1, c.u2, c.u3, c.u4).any { it == true }
}

/** A fact past the end of Almanac's years is absent rather than the end of the sheet. */
private inline fun <T> within(fact: () -> T): T? = try { fact() } catch (_: AlmanacOutOfRangeException) { null }

/** Everything the sheet shows below its title. Throws only when [selected] itself is outside Almanac's years. */
private fun moonSheetFacts(selected: Instant, zone: ZoneId, observer: Observer): MoonSheetFacts {
    val now = look(selected, observer)
    val day = selected.atZone(zone).toLocalDate()
    val events = within { moonEvents(clipToAlmanac(day.atStartOfDay(zone).toInstant()), clipToAlmanac(day.plusDays(1).atStartOfDay(zone).toInstant()), observer) }.orEmpty()
    val rise = events.firstOrNull { it.kind == MoonEventKind.RISE }?.time
    val set = events.firstOrNull { it.kind == MoonEventKind.SET }?.time
    val phases = within { searchMoonPhases(selected, clipToAlmanac(selected.plus(Duration.ofDays(45)))) }.orEmpty()
    val full = phases.firstOrNull { it.phase == MoonPhaseName.FULL }?.time
    val new = phases.firstOrNull { it.phase == MoonPhaseName.NEW }?.time
    val apsides = within { moonApsides(clipToAlmanac(selected.minus(Duration.ofDays(31))), clipToAlmanac(selected.plus(Duration.ofDays(31)))) }.orEmpty()
    fun nearest(kind: MoonApsisKind) = apsides.filter { it.kind == kind }.minByOrNull { Duration.between(it.time, selected).abs() }?.time
    // Five years each way, and the next of each lunar kind in date order: a kind with none inside that window has no row.
    val years = Duration.ofDays(5 * 366L)
    val upcoming = within { lunarEclipses(selected, clipToAlmanac(selected.plus(years))) }.orEmpty().filter { visible(it, observer) }.distinctBy { it.kind }
    return MoonSheetFacts(
        now = now,
        obscuration = within { solarObscuration(selected, observer) },
        rise = rise, set = set, riseLook = rise?.let { within { look(it, observer) } }, setLook = set?.let { within { look(it, observer) } },
        nextFull = full, nextNew = new,
        fullNight = full?.let { within { phaseNight(it, observer) } }, newNight = new?.let { within { phaseNight(it, observer) } },
        distanceKm = moonPosition(selected).distanceKm,
        perigee = nearest(MoonApsisKind.PERIGEE), apogee = nearest(MoonApsisKind.APOGEE),
        lastLunar = within { lunarEclipses(clipToAlmanac(selected.minus(years)), selected) }.orEmpty().lastOrNull { visible(it, observer) },
        upcoming = upcoming,
        lastSolar = within { previousSolarEclipse(selected, observer) },
        nextSolar = within { nextSolarEclipse(selected, observer) },
    )
}

/**
 * Detail §6.7: the Moon sheet below its title. The Moon as it stands here, the tidal range it tends toward, its
 * distance on a drawn orbit, then cards of rows, each with a drawing, that move the timeline to their time. [name],
 * [tide], [lunarNow] and [solarNow] come from the Moon tile, so the sheet names and draws what the tile did.
 */
@Composable
internal fun MoonSheet(
    name: String, phase: Int?, tide: MoonTide, lunarNow: LunarEclipse?, solarNow: Boolean,
    selected: Instant, station: StationIdentity, zone: ZoneId, onJump: (Instant) -> Unit,
) {
    val locale = LocalConfiguration.current.locales[0]
    val observer = remember(station) { Observer(station.latitude, station.longitude) }
    val facts by key(selected, observer, zone) {
        produceState<Result<MoonSheetFacts>?>(null) {
            value = withContext(Dispatchers.Default) {
                try { Result.success(moonSheetFacts(selected, zone, observer)) }
                catch (error: AlmanacOutOfRangeException) { Result.failure(error) }
            }
        }
    }
    val result = facts
    if (result == null) { CircularProgressIndicator(); return }
    val data = result.getOrNull()
    if (data == null) { Text(stringResource(R.string.schedule_unavailable)); return }
    val text = remember(locale, zone, selected) { SheetDates(locale, zone, selected) }
    val whenFormat = stringResource(R.string.moon_when)
    fun whenText(time: Instant?) = time?.let { whenFormat.format(text.day(it), text.clock(it)) } ?: "—"

    Head(name, phase, tide, data, lunarNow, solarNow, selected)
    DistanceCard(data, selected, text, onJump)
    RowCard {
        HorizonRow(stringResource(R.string.moon_rise), data.rise, data.riseLook ?: data.now, rising = true, text, onJump)
        RowDivider()
        HorizonRow(stringResource(R.string.moon_set), data.set, data.setLook ?: data.now, rising = false, text, onJump)
    }
    RowCard {
        SheetRow(stringResource(R.string.moon_next_full), whenText(data.nextFull), data.fullNight, onJump, "moon-next-full") {
            MoonGlyph(1.0, true, 34.dp)
        }
        RowDivider()
        SheetRow(stringResource(R.string.moon_next_new), whenText(data.nextNew), data.newNight, onJump, "moon-next-new") {
            MoonGlyph(0.0, true, 34.dp)
        }
    }
    RowCard {
        LunarRow(stringResource(R.string.moon_last_lunar), data.lastLunar, ::whenText, onJump, "moon-last-lunar")
        RowDivider()
        SolarRow(stringResource(R.string.moon_last_solar), data.lastSolar, ::whenText, onJump, "moon-last-solar")
    }
    if (data.upcoming.isNotEmpty()) RowCard {
        data.upcoming.forEachIndexed { index, eclipse ->
            if (index > 0) RowDivider()
            LunarRow(stringResource(if (index == 0) R.string.moon_next_lunar else R.string.moon_then), eclipse, ::whenText, onJump,
                "moon-next-lunar-${eclipse.kind.name.lowercase()}")
        }
    }
    RowCard { SolarRow(stringResource(R.string.panel_next_solar), data.nextSolar, ::whenText, onJump, "moon-next-solar") }
    Spacer(Modifier.height(16.dp))
}

/** Month and day, with the year only when it is not the selected instant's, and the local clock. */
private class SheetDates(locale: Locale, private val zone: ZoneId, selected: Instant) {
    private val year = selected.atZone(zone).year
    private val monthDay = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "MMMd"), locale).withZone(zone)
    private val monthDayYear = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "yMMMd"), locale).withZone(zone)
    private val time = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "jm"), locale).withZone(zone)
    fun day(at: Instant): String = (if (at.atZone(zone).year == year) monthDay else monthDayYear).format(at)
    fun clock(at: Instant): String = time.format(at)
}

@Composable
private fun Head(name: String, phase: Int?, tide: MoonTide, data: MoonSheetFacts, lunarNow: LunarEclipse?, solarNow: Boolean, selected: Instant) {
    val lit = stringResource(R.string.panel_lit, (data.now.fraction * 100).roundToInt())
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        // The Sun as it is covered at this instant, not at the eclipse's greatest.
        val obscuration = data.obscuration
        if (solarNow && obscuration != null) SolarEclipseGlyph(obscuration, 54.dp)
        else MoonGlyph(data.now.fraction, data.now.waxing, 54.dp, lunarNow?.let { shadow(it, selected) } ?: 0.0,
            lunarNow?.let { wash(it, selected) } ?: 0.0, data.now.tilt)
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(name, style = MaterialTheme.typography.titleLarge)
            Text(lit, style = MaterialTheme.typography.bodySmall, color = Foam.copy(alpha = .55f))
        }
    }
    if (phase != null) Text(stringArrayResource(R.array.panel_phase_explanation)[phase], style = MaterialTheme.typography.bodyMedium,
        color = Foam.copy(alpha = .7f))
    Text(stringResource(tide.label ?: R.string.moon_tidal_range), Modifier.padding(top = 10.dp).testTag("moon-tide-label"),
        style = MaterialTheme.typography.titleSmall)
    Text(stringResource(tide.explanation), style = MaterialTheme.typography.bodyMedium, color = Foam.copy(alpha = .7f))
}

/** Rows that belong together share one card, so rise and set read as one fact about tonight. */
@Composable
private fun RowCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = Color.White.copy(alpha = .05f),
        border = BorderStroke(0.5.dp, Leaf.copy(alpha = .16f))) {
        Column(content = content)
    }
}

@Composable
private fun RowDivider() = HorizontalDivider(Modifier.padding(horizontal = 14.dp), 0.5.dp, Leaf.copy(alpha = .16f))

/** The section-label role: small uppercase monospace, heard in its written case. */
@Composable
private fun MonoLabel(text: String, color: Color = Foam.copy(alpha = .55f), modifier: Modifier = Modifier) {
    Text(text.uppercase(), modifier.semantics { this.contentDescription = text }, style = MaterialTheme.typography.labelSmall,
        fontFamily = FontFamily.Monospace, color = color)
}

/**
 * A drawing, its label and its time. A row with a time to go to is a button that says so, with a chevron; one
 * without stays plain text.
 */
@Composable
private fun SheetRow(label: String, value: String, jumpTo: Instant?, onJump: (Instant) -> Unit, tag: String,
                     labelColor: Color = Foam.copy(alpha = .55f), title: String? = null, mark: @Composable () -> Unit) {
    val action = stringResource(R.string.panel_show_time)
    Row(Modifier.fillMaxWidth().testTag(tag)
        .then(if (jumpTo != null) Modifier.clickable(onClickLabel = action, role = Role.Button) { onJump(jumpTo) }
            else Modifier.semantics(mergeDescendants = true) {})
        .padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(78.dp, 44.dp), contentAlignment = Alignment.Center) { mark() }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            MonoLabel(label, labelColor)
            if (title != null) Text(title, style = MaterialTheme.typography.titleMedium)
            Text(value, style = if (title != null) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                color = if (title != null) Foam.copy(alpha = .55f) else Color.White)
        }
        if (jumpTo != null) Text("›", Modifier.clearAndSetSemantics { }, color = Foam.copy(alpha = .5f),
            style = MaterialTheme.typography.titleMedium)
    }
}

/** Rise and set: the Moon half below the horizon, with the way it is going. No drawing on a day without the event. */
@Composable
private fun HorizonRow(label: String, time: Instant?, look: MoonLook, rising: Boolean, text: SheetDates, onJump: (Instant) -> Unit) {
    SheetRow(label, time?.let(text::clock) ?: "—", time, onJump, if (rising) "moon-rise" else "moon-set") {
        if (time != null) MoonHorizonMark(look, rising)
    }
}

@Composable
private fun LunarRow(label: String, eclipse: LunarEclipse?, whenText: (Instant?) -> String, onJump: (Instant) -> Unit, tag: String) {
    if (eclipse == null) SheetRow(label, stringResource(R.string.moon_none_visible), null, onJump, tag, UmbraLabel) {}
    else SheetRow(label, whenText(eclipse.peak), eclipse.u1 ?: eclipse.p1, onJump, tag, UmbraLabel, lunarName(eclipse.kind)) {
        // Drawn as it looks at greatest: a bite for a partial, a dark disc for a total, a dimming for a penumbral.
        MoonGlyph(1.0, true, 34.dp, shadow(eclipse, eclipse.peak), wash(eclipse, eclipse.peak))
    }
}

@Composable
private fun SolarRow(label: String, eclipse: SolarEclipse?, whenText: (Instant?) -> String, onJump: (Instant) -> Unit, tag: String) {
    if (eclipse == null) SheetRow(label, stringResource(R.string.moon_none_visible), null, onJump, tag, Sun) {}
    else SheetRow(label, whenText(eclipse.peak), eclipse.c1, onJump, tag, Sun, stringResource(when (eclipse.kind) {
        SolarEclipseKind.PARTIAL -> R.string.moon_solar_partial
        SolarEclipseKind.ANNULAR -> R.string.moon_solar_annular
        SolarEclipseKind.TOTAL -> R.string.moon_solar_total
    })) { SolarEclipseGlyph(eclipse.obscuration, 34.dp) }
}

@Composable
private fun lunarName(kind: LunarEclipseKind) = stringResource(when (kind) {
    LunarEclipseKind.TOTAL -> R.string.panel_total_eclipse
    LunarEclipseKind.PARTIAL -> R.string.panel_partial_eclipse
    LunarEclipseKind.PENUMBRAL -> R.string.panel_penumbra
})

/** Fraction of the Moon's diameter in the umbra at [at]: linear between the contacts, exact at them and at greatest. */
private fun shadow(eclipse: LunarEclipse, at: Instant): Double {
    val u1 = eclipse.u1 ?: return 0.0
    val u4 = eclipse.u4 ?: return 0.0
    return ramp(at, u1, eclipse.peak, u4, max(eclipse.magUmbral, 0.0))
}

/** The penumbral dimming at [at], 0 to 1: the only mark a penumbral eclipse makes. */
private fun wash(eclipse: LunarEclipse, at: Instant) = ramp(at, eclipse.p1, eclipse.peak, eclipse.p4, eclipse.magPenumbral.coerceIn(0.0, 1.0))

private fun ramp(at: Instant, start: Instant, peak: Instant, end: Instant, height: Double): Double {
    if (at < start || at > end) return 0.0
    val (from, to) = if (at <= peak) start to peak else end to peak
    val span = Duration.between(from, to).toMillis().absoluteValue
    return if (span == 0L) height else height * Duration.between(from, at).toMillis().absoluteValue / span
}

/**
 * The lit Moon, lit from +x: the near half-disc with the terminator's ellipse added when gibbous and taken away when
 * crescent. [tilt] turns it as it stands in this sky; without one, a waning Moon is mirrored. The eclipse shadow is
 * drawn over the lit part and does not turn with the Moon.
 */
@Composable
private fun MoonGlyph(fraction: Double, waxing: Boolean, size: Dp, umbra: Double = 0.0, wash: Double = 0.0, tilt: Double? = null) {
    Canvas(Modifier.size(size)) { drawMoon(this.size.minDimension, MoonLook(fraction, waxing, tilt), umbra, wash) }
}

/** Draws the Moon in a [disc]-wide square whose top left is the current origin. */
private fun DrawScope.drawMoon(disc: Float, look: MoonLook, umbra: Double = 0.0, wash: Double = 0.0) {
    val r = disc / 2 - 1.dp.toPx()
    val c = Offset(disc / 2, disc / 2)
    drawCircle(Color(0xEB00122C).copy(alpha = .18f), r, c)
    val lit = Path()
    for (step in 0..64) {
        val y = step / 32f - 1f
        val point = Offset(c.x + r * sqrt(max(0f, 1 - y * y)), c.y + r * y)
        if (step == 0) lit.moveTo(point.x, point.y) else lit.lineTo(point.x, point.y)
    }
    for (step in 64 downTo 0) {
        val y = step / 32f - 1f
        lit.lineTo(c.x + r * sqrt(max(0f, 1 - y * y)) * (1 - 2 * look.fraction).toFloat(), c.y + r * y)
    }
    lit.close()
    rotate(look.tilt?.toFloat() ?: if (look.waxing) 0f else 180f, c) { drawPath(lit, Foam) }
    if (umbra > 0 || wash > 0) clipPath(Path().apply { addOval(Rect(c, r)) }) {
        if (wash > 0) drawCircle(Umbra.copy(alpha = (.42 * wash.coerceIn(0.0, 1.0)).toFloat()), r, c)
        if (umbra > 0) drawCircle(Umbra, r, c + Offset((1 - umbra.coerceIn(0.0, 1.0)).toFloat() * 2 * r, 0f))
    }
    drawCircle(Color.White.copy(alpha = .25f), r, c, style = Stroke(0.75.dp.toPx()))
}

/** The Sun with the Moon across it, covering [obscuration] of the disc. */
@Composable
private fun SolarEclipseGlyph(obscuration: Double, size: Dp) {
    Canvas(Modifier.size(size)) {
        val r = this.size.minDimension / 2 - 1.dp.toPx()
        clipPath(Path().apply { addOval(Rect(center, r)) }) {
            drawCircle(Sun, r)
            drawCircle(Color(0xFF04060F), r, center + Offset((1 - obscuration.coerceIn(0.0, 1.0)).toFloat() * 2 * r, 0f))
        }
        drawCircle(Color.White.copy(alpha = .25f), r, style = Stroke(0.75.dp.toPx()))
    }
}

/** The Moon at the horizon, half below the line, with a dashed trail the way it is going and a chevron. */
@Composable
private fun MoonHorizonMark(look: MoonLook, rising: Boolean) {
    Canvas(Modifier.size(78.dp, 44.dp)) {
        val w = size.width
        val ground = size.height - 11.dp.toPx()
        val disc = 26.dp.toPx()
        val trail = Path().apply {
            moveTo(w / 2, ground - 2.dp.toPx())
            quadraticTo(if (rising) w - 13.dp.toPx() else 13.dp.toPx(), ground - 7.dp.toPx(), if (rising) w - 7.dp.toPx() else 7.dp.toPx(), 5.dp.toPx())
        }
        drawPath(trail, Foam.copy(alpha = .22f), style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 3.dp.toPx()))))
        // Masked at the horizon: at moonrise the lower limb is already below it.
        clipRect(bottom = ground) { translate(w / 2 - disc / 2, ground - disc / 2) { drawMoon(disc, look) } }
        drawLine(Brush.horizontalGradient(0f to Color.Transparent, .25f to Foam.copy(alpha = .4f), .75f to Foam.copy(alpha = .4f), 1f to Color.Transparent),
            Offset(0f, ground), Offset(w, ground), 1.dp.toPx())
        val tip = Offset(w / 2 + disc / 2 + 9.dp.toPx(), ground - 9.dp.toPx())
        val half = 3.dp.toPx()
        val dy = if (rising) -half / 2 else half / 2
        drawPath(Path().apply {
            moveTo(tip.x - half, tip.y - dy); lineTo(tip.x, tip.y + dy); lineTo(tip.x + half, tip.y - dy)
        }, Foam.copy(alpha = .55f), style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round))
    }
}

/**
 * Distance from Earth, and the orbit that explains it. The eccentricity is drawn at 0.35 and the ellipse squashed as
 * if seen at an angle, since the real 0.055 reads as a circle and could not show why one date is closest; the
 * kilometres above it are exact. The Moon sits on it by its mean anomaly since perigee.
 */
@Composable
private fun DistanceCard(data: MoonSheetFacts, selected: Instant, text: SheetDates, onJump: (Instant) -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val km = NumberFormat.getIntegerInstance(locale).format((data.distanceKm / 100).roundToLong() * 100)
    RowCard {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp).semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.CenterVertically) {
            MonoLabel(stringResource(R.string.moon_distance), modifier = Modifier.weight(1f))
            Text("$km km", style = MaterialTheme.typography.bodyMedium)
        }
        BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
            val width = maxWidth.value
            val e = .35
            val squash = .42f
            val a = min(max((width - 96) / 2, 40f), (156 - 56) / (2 * squash) * .937f)
            val b = a * sqrt(1 - e * e).toFloat()
            val cy = 12 + b * squash
            val focusX = 48 + a * (1 + e).toFloat()
            fun place(v: Double): Offset {
                val r = a * (1 - e * e) / (1 + e * cos(v))
                return Offset(focusX + (r * cos(v)).toFloat(), cy + (r * sin(v)).toFloat() * squash)
            }
            val anomalisticMonth = 27.554549 * 86_400.0
            val angle = data.perigee?.let {
                val turns = Duration.between(it, selected).seconds / anomalisticMonth
                2 * PI * (turns - floor(turns))
            } ?: 0.0
            val moon = place(angle)
            val near = place(0.0)
            val far = place(PI)
            Column {
                Canvas(Modifier.fillMaxWidth().height((cy + b * squash + 6).dp).testTag("moon-orbit")) {
                    val unit = 1.dp.toPx()
                    fun Offset.px() = Offset(x * unit, y * unit)
                    val orbit = Path()
                    for (step in 0..180) {
                        val point = place(step * PI / 90).px()
                        if (step == 0) orbit.moveTo(point.x, point.y) else orbit.lineTo(point.x, point.y)
                    }
                    orbit.close()
                    drawPath(orbit, Foam.copy(alpha = .22f), style = Stroke(unit, pathEffect = PathEffect.dashPathEffect(floatArrayOf(2 * unit, 4 * unit))))
                    val earth = Offset(focusX, cy).px()
                    // The distance itself, drawn: the segment the heading names.
                    drawLine(Steel.copy(alpha = .45f), earth, moon.px(), unit, pathEffect = PathEffect.dashPathEffect(floatArrayOf(unit, 3 * unit)))
                    drawCircle(Flood, 6.5f * unit, earth)
                    drawCircle(Foam.copy(alpha = .3f), 6.5f * unit, earth, style = Stroke(.75f * unit))
                    if (data.perigee != null) drawCircle(Foam.copy(alpha = .75f), 2.5f * unit, near.px())
                    if (data.apogee != null) drawCircle(Foam.copy(alpha = .75f), 2.5f * unit, far.px())
                    drawCircle(Foam.copy(alpha = .9f), 4.5f * unit, moon.px())
                    drawCircle(Night.copy(alpha = .6f), 4.5f * unit, moon.px(), style = Stroke(unit))
                }
                // Labels go below the orbit, not beside its ends, where the Moon sits whenever it is near either. Each is
                // centred under its end and kept inside the card, and grows with the text rather than clipping.
                val centres = listOfNotNull(data.perigee?.let { near.x }, data.apogee?.let { far.x })
                Layout(content = {
                    data.perigee?.let { OrbitLabel(stringResource(R.string.panel_closest), stringResource(R.string.moon_closest_on, text.day(it)), text.day(it), "moon-perigee") { onJump(it) } }
                    data.apogee?.let { OrbitLabel(stringResource(R.string.panel_farthest), stringResource(R.string.moon_farthest_on, text.day(it)), text.day(it), "moon-apogee") { onJump(it) } }
                }, modifier = Modifier.fillMaxWidth()) { measurables, constraints ->
                    val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
                    layout(constraints.maxWidth, placeables.maxOfOrNull { it.height } ?: 0) {
                        placeables.forEachIndexed { index, label ->
                            val x = centres[index].dp.roundToPx() - label.width / 2
                            label.place(x.coerceIn(0, max(0, constraints.maxWidth - label.width)), 0)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OrbitLabel(label: String, spoken: String, date: String, tag: String, onClick: () -> Unit) {
    val action = stringResource(R.string.panel_show_time)
    Column(Modifier.width(92.dp).heightIn(min = 48.dp).testTag(tag)
        .clickable(onClickLabel = action, role = Role.Button, onClick = onClick)
        .clearAndSetSemantics { contentDescription = spoken },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
        MonoLabel(label, Foam.copy(alpha = .55f))
        Text(date, style = MaterialTheme.typography.labelSmall)
    }
}
