package io.openwaters.slackwater.android.stations

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.alerts.plotZone
import io.openwaters.slackwater.android.core.station.CardCurrentState
import io.openwaters.slackwater.android.core.station.CardCurve
import io.openwaters.slackwater.android.core.station.CardReading
import io.openwaters.slackwater.android.core.station.CurveExtreme
import io.openwaters.slackwater.android.core.station.SpeedUnitKind
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.station.StationSeries
import io.openwaters.slackwater.android.core.station.provider
import io.openwaters.slackwater.android.core.station.series
import io.openwaters.slackwater.android.core.station.formatHeightValue
import io.openwaters.slackwater.android.core.station.formatNauticalMiles
import io.openwaters.slackwater.android.core.station.formatSet
import io.openwaters.slackwater.android.core.station.formatSpeedValue
import io.openwaters.slackwater.android.data.HeightUnits
import io.openwaters.slackwater.android.data.ModelStore
import io.openwaters.slackwater.android.data.ReadingPreferences
import io.openwaters.slackwater.android.data.SetFormat
import io.openwaters.slackwater.android.data.SpeedUnit
import io.openwaters.slackwater.android.data.TidePreviewDownloads
import io.openwaters.slackwater.compassIndex
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

// List §6.2 colours. Colour encodes the water's state, never the station type.
internal val RisingTeal = Color(0xFF2DD4BF)
internal val FallingAmber = Color(0xFFFBBF24)
internal val FloodBlue = Color(0xFF4A9FD8)
internal val EbbAmber = Color(0xFFE8A33D)
internal val CardGoGreen = Color(0xFF88B868)

/** The circular symbol for moving water whose set is unknown (list §6.2, scrubber §9.2). */
internal const val ROTATION_SYMBOL = "↻"

internal val SpeedUnit.kind get() = when (this) {
    SpeedUnit.KNOTS -> SpeedUnitKind.KNOTS
    SpeedUnit.KILOMETRES_PER_HOUR -> SpeedUnitKind.KILOMETRES_PER_HOUR
    SpeedUnit.METRES_PER_SECOND -> SpeedUnitKind.METRES_PER_SECOND
}

/** What the right side of a card prints and says, in the person's units. */
private class ReadingText(val value: String?, val state: String, val stateColor: Color, val glyph: String?,
                          val glyphColor: Color, val glyphRotation: Float, val spoken: String)

@Composable
private fun readingText(reading: CardReading, preferences: ReadingPreferences): ReadingText? {
    val locale = LocalConfiguration.current.locales[0]
    return when (reading) {
        is CardReading.Tide -> {
            val imperial = preferences.heightUnits(locale) == HeightUnits.IMPERIAL
            val value = formatHeightValue(reading.heightMetres, imperial, locale)
            val unit = stringResource(if (imperial) R.string.unit_feet else R.string.unit_metres)
            val spokenUnit = stringResource(if (imperial) R.string.spoken_feet else R.string.spoken_metres)
            val state = stringResource(if (reading.rising) R.string.card_rising else R.string.card_falling)
            ReadingText(
                value = stringResource(R.string.card_value_unit, value, unit),
                state = state,
                stateColor = MaterialTheme.colorScheme.onSurface,
                glyph = if (reading.rising) "↗" else "↘",
                glyphColor = if (reading.rising) RisingTeal else FallingAmber,
                glyphRotation = 0f,
                spoken = stringResource(R.string.card_spoken_reading, value, spokenUnit, state.lowercase(locale)),
            )
        }
        is CardReading.Current -> {
            val unit = preferences.speedUnit
            val value = formatSpeedValue(reading.speedKnots, unit.kind, locale)
            val printed = stringResource(when (unit) {
                SpeedUnit.KNOTS -> R.string.unit_knots
                SpeedUnit.KILOMETRES_PER_HOUR -> R.string.unit_kilometres_per_hour
                SpeedUnit.METRES_PER_SECOND -> R.string.unit_metres_per_second
            })
            val spokenUnit = stringResource(when (unit) {
                SpeedUnit.KNOTS -> R.string.spoken_knots
                SpeedUnit.KILOMETRES_PER_HOUR -> R.string.spoken_kilometres_per_hour
                SpeedUnit.METRES_PER_SECOND -> R.string.spoken_metres_per_second
            })
            val state = stateWord(reading.state)
            val compass = stringArrayResource(R.array.pdf_compass)
            val set = reading.setDegrees?.let {
                if (preferences.setFormat == SetFormat.DEGREES) formatSet(it, asBearing = true) else compass[compassIndex(it)]
            }
            val spokenState = listOfNotNull(state.lowercase(locale), set?.let { stringResource(R.string.card_spoken_set, it) })
                .joinToString(" ")
            val spokenValue = if (reading.approximate) stringResource(R.string.card_spoken_approximate, value) else value
            // Moving water with an unknown set: its speed and a rotation symbol, no phase word or set (list §6.2).
            if (reading.directionUnknown) return ReadingText(
                value = stringResource(if (reading.approximate) R.string.card_value_unit_approximate else R.string.card_value_unit, value, printed),
                state = "",
                stateColor = MaterialTheme.colorScheme.onSurface,
                glyph = ROTATION_SYMBOL,
                glyphColor = MaterialTheme.colorScheme.onSurface,
                glyphRotation = 0f,
                spoken = stringResource(R.string.card_value_unit, spokenValue, spokenUnit),
            )
            ReadingText(
                value = stringResource(if (reading.approximate) R.string.card_value_unit_approximate else R.string.card_value_unit, value, printed),
                state = if (set != null) stringResource(R.string.card_state_set, state, set) else state,
                stateColor = if (reading.state == CardCurrentState.SLACK) CardGoGreen else MaterialTheme.colorScheme.onSurface,
                // The arrow points where the water goes; below the neutral speed a dot replaces it.
                glyph = if (reading.setDegrees != null) "↑" else "•",
                glyphColor = when {
                    reading.setDegrees == null -> MaterialTheme.colorScheme.onSurfaceVariant
                    reading.state == CardCurrentState.SLACK -> CardGoGreen
                    reading.state == CardCurrentState.FLOODING -> FloodBlue
                    else -> EbbAmber
                },
                glyphRotation = reading.setDegrees?.toFloat() ?: 0f,
                spoken = stringResource(R.string.card_spoken_reading,
                    if (reading.approximate) stringResource(R.string.card_spoken_approximate, value) else value, spokenUnit, spokenState),
            )
        }
        is CardReading.Derived -> {
            val state = stateWord(reading.phase)
            ReadingText(
                value = null,
                state = state,
                stateColor = if (reading.phase == CardCurrentState.SLACK) CardGoGreen else MaterialTheme.colorScheme.onSurface,
                glyph = when (reading.phase) {
                    CardCurrentState.FLOODING -> "→"
                    CardCurrentState.EBBING -> "←"
                    CardCurrentState.SLACK -> "•"
                },
                glyphColor = when (reading.phase) {
                    CardCurrentState.FLOODING -> FloodBlue
                    CardCurrentState.EBBING -> EbbAmber
                    CardCurrentState.SLACK -> CardGoGreen
                },
                glyphRotation = 0f,
                spoken = state,
            )
        }
        CardReading.NotDownloaded -> null
        CardReading.Unavailable -> null
    }
}

@Composable
private fun stateWord(state: CardCurrentState) = stringResource(when (state) {
    CardCurrentState.SLACK -> R.string.card_slack
    CardCurrentState.FLOODING -> R.string.card_flooding
    CardCurrentState.EBBING -> R.string.card_ebbing
})

/** "Tide · NOAA", "Tide · JMA", "Current · CHS": what the station measures and whose data it is (detail §11). */
@Composable
internal fun kindLabel(station: StationIdentity): String {
    val provider = station.provider()
    val tide = station.series == StationSeries.Tide
    return when {
        provider == "NOAA" -> stringResource(if (tide) R.string.kind_tide_noaa else R.string.kind_current_noaa)
        provider == "CHS" -> stringResource(if (tide) R.string.kind_tide_chs else R.string.kind_current_chs)
        tide -> stringResource(R.string.kind_tide_source, provider)
        else -> stringResource(R.string.kind_current_source, provider)
    }
}

/** "Tide" or "Current" alone, as Nearby's caption gives it (#305). */
@Composable
internal fun kindName(station: StationIdentity): String =
    stringResource(if (station.series == StationSeries.Tide) R.string.kind_tide else R.string.kind_current)

/**
 * One station as a single tap target, or a plain element when [onOpen] is null: name and region on the left, the
 * live reading on the right, and the 25-hour curve behind them. Reading and curve are computed when the card
 * appears and again whenever [now] moves, which the list advances every 60 seconds.
 *
 * A [caption], as Nearby and the choosers give (list §6), prints below the card and belongs to it: the card and its
 * caption are one tap target and one spoken element, the caption heard last. [captionEnd], a distance, sits at the
 * caption line's end edge and is heard after the rest.
 */
@Composable
internal fun StationCard(
    station: StationIdentity,
    distanceKm: Double?,
    now: Instant,
    preferences: ReadingPreferences,
    load: suspend (at: Instant, thresholdKnots: Double) -> CardData,
    onOpen: (() -> Unit)?,
    modifier: Modifier = Modifier,
    actions: List<CustomAccessibilityAction> = emptyList(),
    caption: List<String> = emptyList(),
    captionEnd: String? = null,
    download: @Composable () -> StationDownloadStatus? = { stationDownloadStatus(station, now) },
) {
    var data by remember(station.id) { mutableStateOf<CardData?>(null) }
    // Once a station has drawn a curve its card keeps that height while it stays on screen, so a refresh that finds
    // none does not shrink it.
    var hadCurve by remember(station.id) { mutableStateOf(false) }
    // A changed comfort current rebuilds the curve's windows at once, not on the next tick.
    val threshold = preferences.effectiveThresholdKn(station.id)
    val canadian = station.kind in downloadKinds
    val revision = if (canadian) {
        val context = LocalContext.current
        remember(context, station.id, station.kind) {
            flow {
                val id = if (station.kind == StationKind.DerivedGate) {
                    TidePreviewDownloads.get(context).downloadTarget(station.id)
                } else station.id
                emitAll(ModelStore.get(context).revisionFor(id))
            }.flowOn(Dispatchers.IO)
        }.collectAsState(0L).value
    } else 0L
    LaunchedEffect(station.id, now, threshold, revision) {
        val loaded = load(now, threshold)
        if (loaded.curve != null) hadCurve = true
        data = loaded
    }
    val reading = data?.reading
    val curve = data?.curve
    val locale = LocalConfiguration.current.locales[0]
    val zone = remember(station.timezone) { station.plotZone() }
    val imperial = preferences.heightUnits(locale) == HeightUnits.IMPERIAL
    val curveValue: (CurveExtreme) -> String? = { extreme ->
        when (extreme.kind) {
            CurveExtreme.Kind.TIDE -> formatHeightValue(extreme.value, imperial, locale)
            CurveExtreme.Kind.CURRENT -> (if (data?.approximate == true) "~" else "") +
                formatSpeedValue(abs(extreme.value), preferences.speedUnit.kind, locale)
            CurveExtreme.Kind.DERIVED -> null
        }
    }
    val spokenCurve = curve?.let { spokenCurve(it, zone, locale, imperial, preferences.speedUnit, data?.approximate == true) }
    val distance = distanceKm?.let { stringResource(R.string.list_distance_nm, formatNauticalMiles(it, locale)) }
    val text = reading?.let { readingText(it, preferences) }
    val pending = reading == CardReading.NotDownloaded || data?.missingCoverage == true
    val status = if (canadian && (pending || data?.partialDownload == true)) download() else null
    val downloadStatus = when {
        data?.expired == true && status in expiredFallbacks -> StationDownloadStatus.Expired
        status == StationDownloadStatus.NotQueued && !pending -> null
        status == StationDownloadStatus.NotDownloaded && !pending -> null
        status != null -> status
        pending -> StationDownloadStatus.NotQueued
        else -> null
    }
    val identity = listOfNotNull(station.name, station.region.ifEmpty { null }, distance).joinToString(", ")
    val label = if (downloadStatus != null) downloadStatus.label?.let { stringResource(it) }
        else if (reading == CardReading.Unavailable) stringResource(R.string.card_unavailable) else null
    val spokenStatus = downloadStatus?.let { stringResource(it.spoken) } ?: label
    val spoken = listOfNotNull(identity, text?.spoken, spokenStatus, spokenCurve,
        (caption + listOfNotNull(captionEnd)).joinToString(", ").ifEmpty { null })
        .joinToString(". ")
    // Every card holds the curve's height while it loads, and a waiting Canadian card keeps it with a data-free
    // skeleton, so the list does not jump when data arrives. A station with no curve at all settles once to the
    // shorter card.
    val showsCurve = data == null || curve != null || pending || hadCurve
    val target = Modifier
        .then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier)
        .clearAndSetSemantics {
            contentDescription = spoken
            if (onOpen != null) {
                role = Role.Button
                onClick { onOpen(); true }
            }
            if (actions.isNotEmpty()) customActions = actions
        }
    val faceSize = Modifier.fillMaxWidth().heightIn(min = if (showsCurve) 168.dp else 96.dp)
    val loading = data == null
    val approximate = data?.approximate == true
    if (caption.isEmpty() && captionEnd == null) {
        CardFace(station, distance, text, label, downloadStatus, loading, pending, showsCurve, curve, zone, approximate,
            curveValue, modifier.then(faceSize).then(target))
        return
    }
    Column(modifier.fillMaxWidth().then(target), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        CardFace(station, distance, text, label, downloadStatus, loading, pending, showsCurve, curve, zone, approximate,
            curveValue, faceSize)
        CaptionLine(caption.joinToString(" · ").ifEmpty { null }, captionEnd)
    }
}

/**
 * The kind at the start and the distance at the end, as iOS's StationChoiceCard lays them out. When the two don't fit
 * on one line the distance goes on the next, still at the end edge.
 */
@Composable
private fun CaptionLine(lead: String?, end: String?) {
    val ink = MaterialTheme.colorScheme.onSurfaceVariant
    val gap = with(androidx.compose.ui.platform.LocalDensity.current) { 12.dp.roundToPx() }
    androidx.compose.ui.layout.Layout(content = {
        if (lead != null) Text(lead, style = MaterialTheme.typography.bodySmall, color = ink)
        if (end != null) Text(end, Modifier.testTag("station-caption-end"), style = MaterialTheme.typography.bodySmall, color = ink,
            textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("station-caption")) { measurables, constraints ->
        val width = constraints.maxWidth
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val leadMeasurable = if (lead != null) measurables.first() else null
        val endMeasurable = if (end != null) measurables.last() else null
        val oneLine = leadMeasurable == null || endMeasurable == null ||
            leadMeasurable.maxIntrinsicWidth(Int.MAX_VALUE) + gap + endMeasurable.maxIntrinsicWidth(Int.MAX_VALUE) <= width
        val leadPlaced = leadMeasurable?.measure(loose)
        val endPlaced = endMeasurable?.measure(loose)
        val height = if (oneLine) maxOf(leadPlaced?.height ?: 0, endPlaced?.height ?: 0)
            else (leadPlaced?.height ?: 0) + (endPlaced?.height ?: 0)
        layout(width, height) {
            leadPlaced?.placeRelative(0, 0)
            endPlaced?.placeRelative(width - endPlaced.width, if (oneLine) 0 else leadPlaced?.height ?: 0)
        }
    }
}

private val downloadKinds = setOf(StationKind.CanadianTide, StationKind.CanadianCurrent, StationKind.DerivedGate)
private val expiredFallbacks = setOf(null, StationDownloadStatus.Offline, StationDownloadStatus.NotQueued, StationDownloadStatus.NotDownloaded)
private val blankDownloadCurves = setOf(StationDownloadStatus.Offline, StationDownloadStatus.Expired, StationDownloadStatus.Failed)

/** The card itself: the rounded surface with the identity rows, the reading and the curve. */
@Composable
private fun CardFace(
    station: StationIdentity, distance: String?, text: ReadingText?, status: String?, downloadStatus: StationDownloadStatus?,
    loading: Boolean, notDownloaded: Boolean,
    showsCurve: Boolean, curve: CardCurve?, zone: ZoneId, approximate: Boolean, curveValue: (CurveExtreme) -> String?,
    modifier: Modifier,
) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        tonalElevation = 2.dp,
        shadowElevation = 2.dp,
        modifier = modifier,
    ) {
        // The curve sits at the card's foot below the identity rows, which grow with the text size, at a fixed height.
        Column(verticalArrangement = Arrangement.SpaceBetween) {
            Row(
                Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = if (showsCurve) 0.dp else 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                val statusOnRight = downloadStatus?.inReading == true && text == null
                val statusColor = if (downloadStatus == StationDownloadStatus.Failed) MaterialTheme.colorScheme.tertiary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                // An unfitted Canadian card shows its identity dimmed, with no reading.
                Column(Modifier.weight(1f).alpha(if (notDownloaded) 0.82f else 1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(station.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val region = station.region.ifEmpty { null }
                    val line = when {
                        region != null && distance != null -> stringResource(R.string.list_region_distance, region, distance)
                        else -> region ?: distance
                    }
                    line?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    if (status != null && !statusOnRight) Text(status, style = MaterialTheme.typography.labelMedium, color = statusColor)
                }
                if (status != null && statusOnRight) {
                    Text(status, Modifier.widthIn(max = 180.dp), style = MaterialTheme.typography.labelMedium, color = statusColor)
                }
                if (text != null) {
                    Column(Modifier.widthIn(max = 180.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        text.value?.let { Text(it, style = MaterialTheme.typography.titleLarge) }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (text.state.isNotEmpty()) Text(text.state, style = MaterialTheme.typography.bodyMedium, color = text.stateColor)
                            text.glyph?.let { Text(it, color = text.glyphColor, modifier = Modifier.rotate(text.glyphRotation)) }
                        }
                    }
                }
            }
            if (showsCurve) {
                val ink = MaterialTheme.colorScheme.onSurface
                val area = Modifier.fillMaxWidth().height(CURVE_HEIGHT)
                when {
                    curve != null -> CardCurveCanvas(curve, zone, approximate, curveValue, ink, area)
                    // The skeleton means data is on its way; a curve that has gone leaves its space empty.
                    loading || (notDownloaded && downloadStatus !in blankDownloadCurves) -> CardCurveSkeleton(ink, area)
                    else -> Spacer(area)
                }
            }
        }
    }
}

/** The curve's band beneath a card's identity rows (list §6.4). */
private val CURVE_HEIGHT = 114.dp

/**
 * "25-hour curve: high tide 6.2 feet at 8:33 AM, …": a tide's turns; a current's peaks with their direction and its
 * slacks, in time order; a derived gate's slack times, which are the only times it has. Null when the span holds none.
 */
@Composable
private fun spokenCurve(
    curve: CardCurve, zone: ZoneId, locale: java.util.Locale, imperial: Boolean, speed: SpeedUnit,
    approximate: Boolean,
): String? {
    val formatter = remember(locale, zone) { cardTimeFormatter(locale, zone) }
    val height = stringResource(if (imperial) R.string.spoken_feet else R.string.spoken_metres)
    val speedUnit = stringResource(when (speed) {
        SpeedUnit.KNOTS -> R.string.spoken_knots
        SpeedUnit.KILOMETRES_PER_HOUR -> R.string.spoken_kilometres_per_hour
        SpeedUnit.METRES_PER_SECOND -> R.string.spoken_metres_per_second
    })
    val flood = stringResource(R.string.curve_spoken_flood)
    val ebb = stringResource(R.string.curve_spoken_ebb)
    val high = stringResource(R.string.alert_high)
    val low = stringResource(R.string.alert_low)
    val slack = stringResource(R.string.card_slack)
    val approximately = stringResource(R.string.card_spoken_approximate, "%s")
    val item = stringResource(R.string.curve_spoken_item, "%1\$s", "%2\$s")
    val slacks = curve.slacks.map { it to slack }
    val moments = if (curve.schematic) slacks else curve.extremes.map { extreme ->
        extreme.time to when (extreme.kind) {
            CurveExtreme.Kind.TIDE -> "${if (extreme.high) high else low} ${formatHeightValue(extreme.value, imperial, locale)} $height"
            else -> {
                val value = formatSpeedValue(abs(extreme.value), speed.kind, locale)
                val printed = if (approximate) approximately.format(value) else value
                "$printed $speedUnit ${if (extreme.value >= 0) flood else ebb}"
            }
        }
    } + if (curve.includesZero) slacks else emptyList()
    val items = moments.sortedBy { it.first }.map { (time, said) -> item.format(said, formatter.format(time)) }
    if (items.isEmpty()) return null
    return stringResource(R.string.curve_spoken, items.joinToString(", "))
}
