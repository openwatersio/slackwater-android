package io.openwaters.slackwater.android.alerts

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import io.openwaters.slackwater.android.R
import androidx.compose.ui.res.stringResource
import android.content.res.Resources
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import io.openwaters.slackwater.android.data.HeightUnits
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.openwaters.slackwater.android.core.planning.*
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ChartAlertSelection(
    val station: StationIdentity, val capability: StationCapabilities, val trigger: AlertTrigger,
    val moment: Instant, val nextEvent: Instant?,
)

data class AlertEditorDraft(
    val rule: AlertRule, val station: StationIdentity, val boundMoment: Instant?, val existing: Boolean = false,
)

/** "Rising past 8.4 ft": a crossing in the reader's height unit, worded as it starts a title. */
internal fun tideCrossingName(resources: Resources, trigger: AlertTrigger.TideCrossing, units: HeightUnits): String =
    crossingText(resources, trigger, units, if (trigger.rising) R.string.alert_rising_past else R.string.alert_falling_past)

private fun crossingText(resources: Resources, trigger: AlertTrigger.TideCrossing, units: HeightUnits, format: Int): String {
    val imperial = units == HeightUnits.IMPERIAL
    return resources.getString(format, formatHeightValue(trigger.heightM, imperial, resources.configuration.locales[0]),
        resources.getString(if (imperial) R.string.unit_feet else R.string.unit_metres))
}

/** "Every low tide", or for a crossing the clause iOS's alertEveryLabel uses: "Every time it rises past 8.4 ft". */
@Composable
internal fun AlertTrigger.everyLabel(units: HeightUnits): String = when (this) {
    is AlertTrigger.TideCrossing -> crossingText(LocalContext.current.resources, this, units,
        if (rising) R.string.alert_every_rising_past else R.string.alert_every_falling_past)
    else -> stringResource(R.string.alert_every, label(units))
}

@Composable
internal fun AlertTrigger.label(units: HeightUnits): String = when (this) {
    AlertTrigger.SlackWindowOpens -> stringResource(R.string.alert_slack_window)
    AlertTrigger.Slack -> stringResource(R.string.alert_slack)
    AlertTrigger.Eclipse -> stringResource(R.string.alert_eclipse)
    is AlertTrigger.CurrentPeak -> stringResource(if (flood) R.string.alert_flood else R.string.alert_ebb)
    is AlertTrigger.TideExtreme -> stringResource(if (high) {
        if (ofDay) R.string.alert_higher_high else R.string.alert_high
    } else if (ofDay) R.string.alert_lower_low else R.string.alert_low)
    // The other labels are worded lower case; the catalog's crossing starts a title, so it is lowered as iOS's
    // alertLineLabel lowers it in every language.
    is AlertTrigger.TideCrossing -> {
        val configuration = LocalConfiguration.current
        tideCrossingName(LocalContext.current.resources, this, units).replaceFirstChar { it.lowercase(configuration.locales[0]) }
    }
}

internal fun StationIdentity.plotZone(): ZoneId = timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneOffset.UTC

internal fun StationIdentity.timeLabel(time: Instant): String =
    DateTimeFormatter.ofPattern("EEE HH:mm z").withZone(plotZone()).format(time)

internal fun ChartAlertSelection.lineDraft(parked: Boolean, rules: List<AlertRule>, now: Instant): AlertEditorDraft? {
    if (!capability.supports(PredictionPurpose.ALERT)) return null
    // A rule waiting for review is reached from the Alerts screen, not offered as set here (alerts §7.1).
    val matches = rules.filter { it.stationId == station.id && it.trigger == trigger && !it.slackNeedsReview }
    val minute = moment.truncatedTo(ChronoUnit.MINUTES)
    val set = matches.firstOrNull { it.once?.truncatedTo(ChronoUnit.MINUTES) == minute }
        ?: if (parked) null else matches.filter { it.once?.let { time -> time >= now } == true }.minByOrNull { it.once!! }
    val existing = set ?: matches.firstOrNull { it.once == null }
    val bound = if (parked) minute else nextEvent?.takeIf { it > now }
    return AlertEditorDraft(existing ?: AlertRule.forEditor(station.id, trigger, bound), station, existing?.once ?: bound, existing != null)
}

@Composable
fun AlertLine(selection: ChartAlertSelection?, parked: Boolean, rules: List<AlertRule>, now: Instant,
              heightUnits: HeightUnits, onEdit: (AlertEditorDraft) -> Unit) {
    val draft = selection?.lineDraft(parked, rules, now) ?: return
    val subject = draft.rule.trigger.label(heightUnits)
    val label = when {
        draft.existing -> stringResource(R.string.alert_set_subject, draft.rule.once?.let {
            stringResource(R.string.alert_subject_time, subject, draft.station.timeLabel(it))
        } ?: draft.rule.trigger.everyLabel(heightUnits))
        parked -> stringResource(R.string.alert_pressed_subject, subject, draft.station.timeLabel(selection.moment))
        else -> stringResource(R.string.alert_set_action)
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = androidx.compose.ui.Alignment.Center) {
        TextButton(onClick = { onEdit(draft) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(label) }
    }
}

/** Attach to the detail plot. Hit testing returns null on the day row. Parking stops chart motion. */
@Composable
fun Modifier.chartAlertPress(
    supported: Boolean, selectionAt: (Offset) -> ChartAlertSelection?,
    center: ChartAlertSelection?, navigation: List<CustomAccessibilityAction> = emptyList(), onPark: (ChartAlertSelection) -> Unit,
): Modifier {
    if (!supported) return semantics { customActions = navigation }
    val select by rememberUpdatedState(selectionAt)
    val park by rememberUpdatedState(onPark)
    val haptic = LocalHapticFeedback.current
    val actionLabel = stringResource(R.string.alert_set_action)
    return semantics {
        val centerAction = center?.takeIf { it.capability.supports(PredictionPurpose.ALERT) }?.let {
            CustomAccessibilityAction(actionLabel) { park(it); true }
        }
        customActions = listOfNotNull(centerAction) + navigation
    }.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val selected = select(down.position) ?: return@awaitEachGesture
            if (!selected.capability.supports(PredictionPurpose.ALERT)) return@awaitEachGesture
            val canceled = withTimeoutOrNull(500L) {
                do {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull true
                } while (change.pressed && !change.isConsumed && (change.position - down.position).getDistance() <= viewConfiguration.touchSlop)
                true
            }
            if (canceled == null) {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                park(selected)
                do {
                    val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
            }
        }
    }
}

internal fun markerMinutes(events: List<AlertOccurrence>, tile: TimeSpan): List<Instant> =
    events.map { it.event.truncatedTo(ChronoUnit.MINUTES) }
        .filter { it >= tile.start && it < tile.end }.distinct().sorted()

/** Call once for the loaded detail window, sharing the result across all its chart tiles. */
@Composable
fun rememberAlertMarkers(
    detail: Boolean, selection: ChartAlertSelection, rules: List<AlertRule>, window: TimeSpan,
    thresholdKnots: Double, repository: PredictionRepository,
): List<Instant> {
    val station = selection.station
    if (!detail || !selection.capability.supports(PredictionPurpose.ALERT)) return emptyList()
    val relevant = rules.filter { it.stationId == station.id && it.enabled && !it.heightNeedsReview }
    val markers = remember(station, relevant, window, thresholdKnots, repository) { mutableStateOf(emptyList<Instant>()) }
    LaunchedEffect(markers) {
        markers.value = withContext(Dispatchers.Default) {
            val zone = station.plotZone()
            markerMinutes(relevant.flatMap {
                OccurrenceResolver.resolve(it, repository, window, zone, station.latitude, station.longitude, thresholdKnots)
            }, window)
        }
    }
    return markers.value
}

/** Draw above a detail tile's curve. A shared boundary belongs to the following tile. */
@Composable
fun AlertMarkerOverlay(markers: List<Instant>, tile: TimeSpan, modifier: Modifier = Modifier) {
    val ink = MaterialTheme.colorScheme.primary
    Canvas(modifier.clipToBounds()) {
        val widthMs = Duration.between(tile.start, tile.end).toMillis()
        if (widthMs <= 0) return@Canvas
        val radius = 4.dp.toPx()
        val stroke = 1.dp.toPx()
        for (time in markers) {
            if (time < tile.start || time >= tile.end) continue
            val x = size.width * (Duration.between(tile.start, time).toMillis().toDouble() / widthMs).toFloat()
            drawLine(ink.copy(alpha = 0.65f), Offset(x, radius * 2.5f), Offset(x, size.height), stroke)
            val bell = Path().apply {
                moveTo(x - radius, radius * 1.9f)
                cubicTo(x - radius * 0.5f, radius * 1.5f, x - radius, stroke, x, stroke)
                cubicTo(x + radius, stroke, x + radius * 0.5f, radius * 1.5f, x + radius, radius * 1.9f)
                close()
            }
            drawPath(bell, ink, style = Stroke(stroke))
            drawCircle(ink, stroke, Offset(x, radius * 2.2f))
        }
    }
}
