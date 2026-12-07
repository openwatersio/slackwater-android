package io.openwaters.slackwater.android.core.map

import io.openwaters.slackwater.*
import io.openwaters.slackwater.android.core.downloads.isUnknownVector
import io.openwaters.slackwater.android.core.station.StationId
import java.time.Duration
import java.time.Instant
import kotlin.math.*

data class MapPinState(val state: String = "unknown", val reading: String? = null,
                       val bearing: Double? = null, val gauge: Int? = null)

private const val HALF_HOUR = 1800L
private val speeds = mapOf("M2" to 28.9841, "S2" to 30.0, "N2" to 28.4397, "K2" to 30.0821,
    "K1" to 15.0411, "O1" to 13.9430, "P1" to 14.9589, "Q1" to 13.3987)

fun tideRangeProxy(amplitudes: Map<String, Double>): Double =
    amplitudes.entries.sumOf { (name, amplitude) -> amplitude * (speeds[name] ?: 0.0) }

fun tidePinState(now: Instant, detailed: Boolean, rangeProxy: Double,
                 heights: (Instant, Instant, Double) -> List<TidePoint>,
                 extremes: (Instant, Instant) -> List<TideExtreme>, formatHeight: (Double) -> String): MapPinState {
    // Engine steps snap to the grid. The first two heights straddle now.
    val delta = if (rangeProxy > 0) {
        val pair = heights(now, now.plusSeconds(HALF_HOUR), HALF_HOUR.toDouble())
        pair.getOrNull(1)?.let { it.heightMetres - pair.first().heightMetres }
    } else null
    val rising = if (delta != null && abs(delta) >= 0.01 && abs(delta) / rangeProxy >= 0.0004) delta > 0
        else extremes(now, now.plusSeconds(30 * 3600)).firstOrNull { it.time > now }
            ?.let { it.kind == ExtremeKind.HIGH } ?: return MapPinState()
    val height = if (detailed) heights(now, now.plusSeconds(1), 1.0).firstOrNull()?.heightMetres else null
    val turns = if (height != null) extremes(now.minusSeconds(15 * 3600), now.plusSeconds(15 * 3600)) else emptyList()
    return tidePinReadout(rising, height, turns, now, formatHeight)
}

fun tidePinReadout(rising: Boolean, height: Double?, turns: List<TideExtreme>, now: Instant,
                   formatHeight: (Double) -> String): MapPinState {
    val state = if (rising) "rising" else "falling"
    if (height == null) return MapPinState(state)
    val prev = turns.lastOrNull { it.time <= now }
    val next = turns.firstOrNull { it.time > now }
    val gauge = if (prev != null && next != null && prev.kind != next.kind &&
        (next.kind == ExtremeKind.HIGH) == rising && abs(next.heightMetres - prev.heightMetres) > 0.01) {
        val low = min(prev.heightMetres, next.heightMetres)
        (((height - low) / abs(next.heightMetres - prev.heightMetres)).coerceIn(0.0, 1.0) * 8).roundToInt()
    } else null
    return MapPinState(state, formatHeight(height), gauge = gauge)
}

private val rampAnchors = listOf(3.0, 8.0, 12.0)
private val rampColors = listOf(0xF5C96B, 0xE8763C, 0xC93A32)

fun currentSpeedColor(speed: Double, lift: Double = 0.0): String = "#" + currentSpeedRgb(speed, lift).toString(16).padStart(6, '0')

/** The speed ramp at [speed] as 0xRRGGBB, lifted toward white by [lift]: yellow to 3 kn, orange at 8, red from 12. */
private fun currentSpeedRgb(speed: Double, lift: Double = 0.0): Int {
    val v = speed.coerceIn(rampAnchors.first(), rampAnchors.last())
    val hi = if (v <= rampAnchors[1]) 1 else 2
    val f = (v - rampAnchors[hi - 1]) / (rampAnchors[hi] - rampAnchors[hi - 1])
    fun channel(shift: Int): Int {
        val a = (rampColors[hi - 1] shr shift) and 255
        val b = (rampColors[hi] shr shift) and 255
        val c = a + f * (b - a)
        return (c + (255 - c) * lift).roundToInt()
    }
    return (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
}

/** Where the speed thread starts to show: clear below this, fading in to the ramp's yellow at its first anchor. */
private const val THREAD_FADE_FROM_KN = 0.5

/**
 * The speed thread's ink at [speedKn], as ARGB: clear under 0.5 kn, the ramp's yellow fading in up to 3 kn, then the
 * ramp itself, so the same speed threads the same colour on every station. Cards and the detail strip both draw it.
 */
fun speedThreadArgb(speedKn: Double): Int {
    val kn = abs(speedKn)
    val alpha = ((kn - THREAD_FADE_FROM_KN) / (rampAnchors.first() - THREAD_FADE_FROM_KN)).coerceIn(0.0, 1.0)
    return ((alpha * 255).roundToInt() shl 24) or currentSpeedRgb(kn)
}

/**
 * Current charts §2 and §6.1: a pin's colour and reading come from the full current speed, [magnitude], and its arrow
 * from the vector's [set], else the published bearing for [signed]'s sign. A subordinate or Canadian station passes
 * neither and reads its signed axis speed; a one-axis harmonic station's vector is its axis speed on its published
 * bearing. Only a true zero is slack: the go colour and no arrow.
 */
fun currentPinState(signed: Double?, floodBearing: Double?, ebbBearing: Double?,
                    detailed: Boolean, magnitude: Double? = null, set: Double? = null,
                    formatSpeed: (Double) -> String): MapPinState {
    if (signed == null || !signed.isFinite()) return MapPinState()
    val speed = magnitude?.takeIf(Double::isFinite) ?: abs(signed)
    if (speed == 0.0) return MapPinState("#88b868", if (detailed) formatSpeed(0.0) else null, null)
    return MapPinState(currentSpeedColor(speed, lift = 0.3), if (detailed) formatSpeed(speed) else null,
        set ?: if (signed >= 0) floodBearing else ebbBearing)
}

class ReferenceCurrentEvents {
    private var bucket: Long? = null
    private val events = mutableMapOf<StationId, List<CurrentEvent>>()

    @Synchronized
    fun events(id: StationId, now: Instant, load: (Instant, Instant) -> List<CurrentEvent>): List<CurrentEvent> {
        val next = Math.floorDiv(now.epochSecond, HALF_HOUR)
        if (next != bucket) {
            events.clear()
            bucket = next
        }
        val start = Instant.ofEpochSecond(next * HALF_HOUR)
        return events.getOrPut(id) { load(start.minusSeconds(17 * 3600), start.plusSeconds(HALF_HOUR + 17 * 3600)) }
    }
}

// Engine 0.1's reduction is internal (https://github.com/openwatersio/slackwater/issues/588). Apply its offsets to the shared reference
// events, then evaluate the half-cosine between the nearest reduced events. The
// events must be the reference's major-axis ones, as the engine reduces: a
// reference's own events drop crossings where it still runs across its axis.
fun subordinateCurrentSpeed(now: Instant, referenceEvents: List<CurrentEvent>, station: SubordinateCurrentStation): Double? {
    var nextPhase: CurrentEventKind? = null
    var before: Pair<Instant, Double>? = null
    var after: Pair<Instant, Double>? = null
    for (event in referenceEvents.asReversed()) {
        val (offset, speed) = when (event.kind) {
            CurrentEventKind.MAX_FLOOD, CurrentEventKind.MIN_FLOOD -> station.floodTimeOffsetSeconds to event.speedKnots * station.floodSpeedRatio
            CurrentEventKind.MAX_EBB, CurrentEventKind.MIN_EBB -> station.ebbTimeOffsetSeconds to event.speedKnots * station.ebbSpeedRatio
            CurrentEventKind.SLACK -> when (nextPhase) {
                CurrentEventKind.MAX_FLOOD -> station.slackBeforeFloodOffsetSeconds to 0.0
                CurrentEventKind.MAX_EBB -> station.slackBeforeEbbOffsetSeconds to 0.0
                else -> continue
            }
        }
        // A slack's offset follows the next maximum; a lull keeps the phase without reversing it.
        if (event.kind == CurrentEventKind.MAX_FLOOD || event.kind == CurrentEventKind.MAX_EBB) nextPhase = event.kind
        val time = shifted(event.time, offset)
        if (time == now) return speed
        if (time < now && (before == null || time > before.first)) before = time to speed
        if (time > now && (after == null || time < after.first)) after = time to speed
    }
    val left = before ?: return null
    val right = after ?: return null
    val fraction = Duration.between(left.first, now).toNanos().toDouble() /
        Duration.between(left.first, right.first).toNanos()
    return left.second + (right.second - left.second) * (1 - cos(PI * fraction)) / 2
}

// The engine adds offsets in floating epoch seconds, so a reduced slack lands on the
// engine's own instant, where the pin then reads a true zero.
private fun shifted(time: Instant, seconds: Double): Instant {
    val value = time.epochSecond.toDouble() + time.nano / 1e9 + seconds
    val whole = floor(value)
    return Instant.ofEpochSecond(whole.toLong(), ((value - whole) * 1e9).roundToLong())
}

/**
 * CHS data model §6: the Dodd Narrows arrow follows the downloaded full vector, and a fitted Dodd, whose samples carry
 * its published flood or ebb bearing, takes that bearing. A zero vector, or water moving with no known direction, has no
 * arrow.
 */
fun doddMapVector(points: List<CurrentPoint>, floodBearing: Double?, ebbBearing: Double?, now: Instant): CurrentVector? =
    points.vectorAt(now, floodBearing, ebbBearing)?.takeIf { it.directionDegrees != null && it.magnitudeKnots.isFinite() }

/**
 * CHS data model §6: a patch anchor's signed axis share, or null where the reading rests on a measured speed whose
 * direction is missing, so the patch is omitted rather than drawn from a chart estimate.
 */
fun patchAnchorSpeed(points: List<CurrentPoint>, now: Instant): Double? {
    val at = points.binarySearchBy(now) { it.time }
    val near = if (at >= 0) listOf(at) else listOf(-at - 2, -at - 1)
    if (near.any { points.getOrNull(it)?.isUnknownVector == true }) return null
    return points.speedAt(now)?.takeIf { it.isFinite() }
}
