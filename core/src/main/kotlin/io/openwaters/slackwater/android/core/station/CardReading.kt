package io.openwaters.slackwater.android.core.station

import io.openwaters.slackwater.android.core.prediction.directionUnknownAt
import io.openwaters.slackwater.CurrentState
import io.openwaters.slackwater.ExtremeKind
import io.openwaters.slackwater.android.core.prediction.PredictionResult
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.prediction.StationCapabilities
import io.openwaters.slackwater.android.core.prediction.TimeSpan
import io.openwaters.slackwater.android.core.prediction.readingAt
import io.openwaters.slackwater.compassPoint
import io.openwaters.slackwater.readTide
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormatSymbols
import java.text.NumberFormat
import java.time.Duration
import java.time.Instant
import java.util.Locale

/** Below this full speed the water's direction means nothing, so the card shows a neutral dot instead of a set. */
const val CARD_NEUTRAL_SET_KNOTS = 0.05

/** A derived gate reads Slack within this of a derived slack, the timing's own uncertainty. */
val DERIVED_SLACK_WINDOW: Duration = Duration.ofMinutes(12)

/**
 * How far from its reading a derived gate takes the nearest slack outside its span, as iOS's card reads 30 hours
 * either side of now. The repository searches this far past each end of the span, which covers every reading in it.
 */
val DERIVED_PHASE_REACH: Duration = Duration.ofHours(30)

/** The span a card loads around its moment: 1.5 tidal swings back and 2.5 ahead, one swing being 6.21 hours. */
fun cardSpan(at: Instant): TimeSpan {
    val swing = Duration.ofSeconds((6.21 * 3600).toLong())
    return TimeSpan(at.minus(swing.multipliedBy(3).dividedBy(2)), at.plus(swing.multipliedBy(5).dividedBy(2)))
}

enum class CardCurrentState { SLACK, FLOODING, EBBING }

/** What a station card shows on its right side at one moment (list §6.2). */
sealed interface CardReading {
    data class Tide(val heightMetres: Double, val rising: Boolean) : CardReading

    /**
     * [speedKnots] is the full water speed. [setDegrees] is null for the neutral dot, below
     * [CARD_NEUTRAL_SET_KNOTS] or with no known bearing, and for the rotation symbol of [directionUnknown].
     * [approximate] marks an early or bounded Canadian model, printed with "~". [directionUnknown] marks moving water
     * whose set is unknown: the card prints its speed with a rotation symbol and no phase word or set (list §6.2).
     */
    data class Current(
        val speedKnots: Double,
        val state: CardCurrentState,
        val setDegrees: Double?,
        val approximate: Boolean,
        val directionUnknown: Boolean = false,
    ) : CardReading

    data class Derived(val phase: CardCurrentState) : CardReading

    /** No predictions on this device yet: a Canadian station waiting for its download. */
    data object NotDownloaded : CardReading

    /** Predictions exist but not for this moment, or the station cannot be read. */
    data object Unavailable : CardReading
}

/** A reading whose numbers are not finite (a damaged downloaded model) reads as unavailable rather than crashing. */
fun cardReading(result: PredictionResult, at: Instant): CardReading = when (val reading = rawCardReading(result, at)) {
    is CardReading.Tide -> if (reading.heightMetres.isFinite()) reading else CardReading.Unavailable
    is CardReading.Current ->
        if (reading.speedKnots.isFinite() && reading.setDegrees?.isFinite() != false) reading else CardReading.Unavailable
    else -> reading
}

private fun rawCardReading(result: PredictionResult, at: Instant): CardReading = when (result) {
    is PredictionResult.Unavailable ->
        if (result.reason == PredictionResult.Reason.MISSING_DOWNLOAD) CardReading.NotDownloaded else CardReading.Unavailable
    is PredictionResult.Disjoint ->
        result.blocks.firstOrNull { at in it.coverage }?.let { rawCardReading(it, at) } ?: CardReading.Unavailable
    is PredictionResult.Ready -> if (at !in result.coverage) CardReading.Unavailable else readSeries(result, at)
}

private fun readSeries(result: PredictionResult.Ready, at: Instant): CardReading = when (val series = result.series) {
    is PredictionSeries.Tide -> readTide(at, series.points, series.rates, series.events)
        ?.let { CardReading.Tide(it.heightMetres, it.rising) } ?: CardReading.Unavailable
    is PredictionSeries.Current -> series.readingAt(at)?.let { reading ->
        val state = when (reading.state) {
            CurrentState.SLACK -> CardCurrentState.SLACK
            CurrentState.FLOODING, CurrentState.MAX_FLOOD, CurrentState.MIN_FLOOD -> CardCurrentState.FLOODING
            CurrentState.EBBING, CurrentState.MAX_EBB, CurrentState.MIN_EBB -> CardCurrentState.EBBING
        }
        val set = reading.directionDegrees?.takeIf { reading.magnitudeKnots >= CARD_NEUTRAL_SET_KNOTS }
        CardReading.Current(reading.magnitudeKnots, state, set, result.approximate, series.directionUnknownAt(at, reading))
    } ?: CardReading.Unavailable
    is PredictionSeries.Derived -> derivedPhase(series, at)?.let(CardReading::Derived) ?: CardReading.Unavailable
}

/**
 * The slacks a derived gate reads at [at]: those in its span, and the nearest ones outside it within
 * [DERIVED_PHASE_REACH] of [at], so every surface reads the same evidence whatever span it loaded.
 */
fun PredictionSeries.Derived.slacksAround(at: Instant): List<PredictionSeries.DerivedSlack> {
    fun near(slack: PredictionSeries.DerivedSlack?) = slack?.takeIf { Duration.between(it.time, at).abs() <= DERIVED_PHASE_REACH }
    return listOfNotNull(near(before)) + slacks + listOfNotNull(near(after))
}

/** A derived gate's phase, read from its slacks and the nearest ones outside its span. */
fun derivedPhase(series: PredictionSeries.Derived, at: Instant): CardCurrentState? = derivedPhase(series.slacksAround(at), at)

/** Slack near a derived slack; otherwise flooding toward a high-water slack, ebbing toward a low-water one. */
fun derivedPhase(slacks: List<PredictionSeries.DerivedSlack>, at: Instant): CardCurrentState? {
    if (slacks.isEmpty()) return null
    if (slacks.any { Duration.between(it.time, at).abs() <= DERIVED_SLACK_WINDOW }) return CardCurrentState.SLACK
    val next = slacks.firstOrNull { it.time > at }
    // Past the last slack, the water runs away from that slack's level.
    val rising = next?.let { it.referenceTurn == ExtremeKind.HIGH } ?: (slacks.last().referenceTurn == ExtremeKind.LOW)
    return if (rising) CardCurrentState.FLOODING else CardCurrentState.EBBING
}

// The conversions the Android tables, query answers and alert thresholds use, so a card agrees with them.
private const val METRES_PER_FOOT = 0.3048

private fun decimal(value: Double, places: Int, locale: Locale): String {
    // The shortest decimal form rounds half away from zero, as ICU does; a value printing as zero loses its sign.
    var rounded = BigDecimal(value.toString()).setScale(places, RoundingMode.HALF_UP)
    if (rounded.signum() == 0) rounded = rounded.abs()
    return NumberFormat.getNumberInstance(locale).apply {
        isGroupingUsed = false
        minimumFractionDigits = places
        maximumFractionDigits = places
    }.format(rounded)
}

/** Feet to one decimal or metres to two, without the unit. */
fun formatHeightValue(metres: Double, imperial: Boolean, locale: Locale): String =
    if (imperial) decimal(metres / METRES_PER_FOOT, 1, locale) else decimal(metres, 2, locale)

/** A height in metres, read in feet or metres. */
fun heightInUnit(metres: Double, imperial: Boolean): Double = if (imperial) metres / METRES_PER_FOOT else metres

/** A height read in feet or metres, in metres. */
fun heightInMetres(value: Double, imperial: Boolean): Double = if (imperial) value * METRES_PER_FOOT else value

private val PLAIN_DECIMAL = Regex("-?(\\d+\\.?\\d*|\\.\\d+)")

/**
 * A height typed in feet or metres, read in [locale] as [formatHeightValue] prints it there: its digits, minus sign
 * and decimal separator, so a German reader's "2,5" is 2.5. A dot is a decimal point in every locale, since the
 * printed heights never group digits. Null for anything else, an exponent or a grouped number among them.
 */
fun parseHeightValue(text: String, locale: Locale): Double? {
    val symbols = DecimalFormatSymbols.getInstance(locale)
    val zero = symbols.zeroDigit
    // Hebrew, Arabic and Persian print a bidi mark before the minus sign.
    val plain = text.trim().filterNot { Character.getType(it) == Character.FORMAT.toInt() }.map { c ->
        when {
            c in zero..zero + 9 -> '0' + (c - zero)
            c == symbols.decimalSeparator -> '.'
            c == symbols.minusSign || c == '−' -> '-'
            else -> c
        }
    }.joinToString("")
    return plain.takeIf(PLAIN_DECIMAL::matches)?.toDouble()
}

/** Whether a height in metres stays finite in both units, so [formatHeightValue] can print it in either. */
fun heightShowsInEitherUnit(metres: Double): Boolean = metres.isFinite() && (metres / METRES_PER_FOOT).isFinite()

enum class SpeedUnitKind(val perKnot: Double) { KNOTS(1.0), KILOMETRES_PER_HOUR(1.852), METRES_PER_SECOND(1.852 / 3.6) }

/** One decimal in the chosen unit, without the unit. */
fun formatSpeedValue(knots: Double, unit: SpeedUnitKind, locale: Locale): String = decimal(knots * unit.perKnot, 1, locale)

/** A set as a 16-point compass direction ("SW") or a three-digit true bearing ("225°"). */
fun formatSet(degrees: Double, asBearing: Boolean): String {
    if (!asBearing) return compassPoint(degrees)
    val whole = ((Math.round(degrees) % 360 + 360) % 360).toInt()
    return String.format(Locale.ROOT, "%03d°", whole)
}
