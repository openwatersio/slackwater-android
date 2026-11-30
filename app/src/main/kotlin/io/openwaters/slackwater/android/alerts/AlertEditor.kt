package io.openwaters.slackwater.android.alerts

import io.openwaters.slackwater.android.StationDialogContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import io.openwaters.slackwater.android.R
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.openwaters.slackwater.android.core.planning.*
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.station.formatHeightValue
import io.openwaters.slackwater.android.core.station.heightInMetres
import io.openwaters.slackwater.android.core.station.heightShowsInEitherUnit
import io.openwaters.slackwater.android.core.station.parseHeightValue
import io.openwaters.slackwater.android.data.AndroidPredictionRepository
import io.openwaters.slackwater.android.data.HeightUnits
import io.openwaters.slackwater.android.data.ModelStore
import io.openwaters.slackwater.android.data.ReadingPreferencesStore
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

@Composable
private fun leadOptions() = linkedMapOf(0L to stringResource(R.string.alert_on_time), 900L to stringResource(R.string.alert_15min),
    1800L to stringResource(R.string.alert_30min), 3600L to stringResource(R.string.alert_1hour), 10800L to stringResource(R.string.alert_3hours), 86400L to stringResource(R.string.alert_1day))

@Composable
private fun <T> Choice(label: String, value: T, options: Map<T, String>, onChoose: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelLarge)
        Box {
            TextButton(onClick = { open = true }) { Text(options.getValue(value)) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { (key, title) ->
                    DropdownMenuItem(text = { Text(title) }, onClick = { onChoose(key); open = false })
                }
            }
        }
    }
}

@Composable
fun AlertEditor(initial: AlertEditorDraft, premium: Boolean, heightUnits: HeightUnits, onSave: (AlertRule) -> Unit,
                onDelete: (UUID) -> Unit, onPremium: () -> Unit, onDismiss: () -> Unit,
                models: ModelStore = ModelStore.get(LocalContext.current),
                repository: PredictionRepository? = null,
                thresholdKnots: Double? = null) = StationDialogContent {
    val original = initial.rule
    var repeating by rememberSaveable(original) { mutableStateOf(original.once == null) }
    var lead by rememberSaveable(original) { mutableLongStateOf(original.leadSeconds) }
    var sun by rememberSaveable(original) { mutableStateOf(original.sun) }
    // Alerts §6: the review sheet starts with the alert On.
    var enabled by rememberSaveable(original) { mutableStateOf(original.enabled || original.slackNeedsReview) }
    val crossing = original.trigger as? AlertTrigger.TideCrossing
    val imperial = heightUnits == HeightUnits.IMPERIAL
    // The field reads and takes the height in the reader's unit and locale, rounded as the lead prints it.
    val locale = LocalConfiguration.current.locales[0]
    val shown = crossing?.takeUnless { original.heightNeedsReview }?.let { formatHeightValue(it.heightM, imperial, locale) }.orEmpty()
    var height by rememberSaveable(original, heightUnits, locale) { mutableStateOf(shown) }
    // Text left as shown keeps the stored height, so saving in feet does not move a threshold set in metres.
    val level = if (crossing != null && shown.isNotEmpty() && height == shown) crossing.heightM
        else parseHeightValue(height, locale)?.let { heightInMetres(it, imperial) }?.takeIf(::heightShowsInEitherUnit)
    val trigger = if (crossing != null && level != null) crossing.copy(heightM = level) else original.trigger
    val bound = if (repeating) null else initial.boundMoment
    val draft = original.copy(trigger = trigger, once = bound, leadSeconds = lead, sun = sun, enabled = enabled, heightNeedsReview = false,
        slackNeedsReview = false, reviewNotified = false)
    val context = LocalContext.current
    val stored = remember(context, models) { AndroidPredictionRepository(context, models) }
    val predictions = repository ?: stored
    val savedThreshold by remember(context, initial.station.id) {
        ReadingPreferencesStore.get(context).preferences.map { it.getOrNull()?.effectiveThresholdKn(initial.station.id) }
    }.collectAsState(null)
    val threshold = thresholdKnots ?: savedThreshold
    // Alerts §7.2: a one-time window alert can be saved after its moment while its selected opening is ahead. The
    // sheet resolves that opening off the main thread and keeps Save off until it knows.
    val window = draft.windowRule
    // A model landing or being replaced while the sheet is open changes the opening.
    val modelRevision by models.revision.collectAsState()
    val opening by produceState<OpeningAvailability?>(null, draft, threshold, modelRevision) {
        value = null
        val knots = threshold ?: return@produceState
        val candidate = draft.saved(knots, original.takeIf { initial.existing })
        value = withContext(Dispatchers.Default) {
            try {
                OccurrenceResolver.openingAvailability(candidate, predictions, initial.station.plotZone(),
                    initial.station.latitude, initial.station.longitude, knots, Instant.now())
            } catch (_: java.time.DateTimeException) {
                OpeningAvailability.Unavailable
            } catch (_: IllegalArgumentException) {
                // Outside the predictions' limits: nothing the sheet can offer.
                OpeningAvailability.Unavailable
            }
        }
    }
    val reminderMoment = (opening as? OpeningAvailability.Available)?.opening ?: bound
    // The scheduler keeps a one-time window alert for six hours after its moment while it waits (alerts §6).
    val lastSave = if (window) bound?.plus(AlertRule.ONCE_REACH) else bound
    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(reminderMoment, lead, lastSave) {
        now = Instant.now()
        for (edge in listOfNotNull(reminderMoment?.minusSeconds(lead), reminderMoment, reminderMoment?.plusSeconds(60), lastSave).sorted()) {
            if (edge.isAfter(now)) delay(java.time.Duration.between(now, edge).toMillis() + 1)
            now = Instant.now()
        }
    }
    val past = lastSave != null && (if (window) lastSave < now else lastSave <= now)
    val openingAllowsSave = !window || opening?.allowsSave(now, lead) == true
    // Only an edit sends an overdue reminder, so an existing rule saved as it is gets no promise.
    val edit = !initial.existing || draft != original
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (initial.existing) stringResource(R.string.alert_edit) else stringResource(R.string.alert_set_action)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${initial.station.name} · ${trigger.label(heightUnits)}")
                if (initial.station.kind == StationKind.CanadianCurrent) {
                    val minutes by produceState<Int?>(null, predictions, initial.station.id) {
                        models.revision.collect {
                            val at = Instant.now()
                            val result = predictions.load(initial.station.id, TimeSpan(at, at), PredictionPurpose.ALERT)
                            value = (result as? PredictionResult.Ready)?.slackErrorBoundMinutes
                        }
                    }
                    minutes?.let { Text(stringResource(R.string.detail_bound, initial.station.name, it)) }
                }
                if (crossing != null) {
                    OutlinedTextField(value = height, onValueChange = { height = it }, singleLine = true,
                        label = { Text(stringResource(R.string.alert_plot_tide, stringResource(if (imperial) R.string.unit_feet else R.string.unit_metres))) },
                        supportingText = if (original.heightNeedsReview) ({ Text(stringResource(R.string.reminder_reset_height)) }) else null)
                }
                val every = trigger.everyLabel(heightUnits)
                if (initial.boundMoment != null) {
                    Choice(stringResource(R.string.alert_repeat), repeating, mapOf(false to stringResource(R.string.alert_once), true to every)) { repeating = it }
                } else Text(every)
                bound?.let { Text(initial.station.timeLabel(it)) }
                val leadOptions = leadOptions()
                val leads = if (lead in leadOptions) leadOptions else leadOptions + (lead to stringResource(R.string.alert_seconds, lead))
                Choice(stringResource(R.string.alert_remind), lead, leads) { lead = it }
                Choice(stringResource(R.string.alert_sun), sun, mapOf(null to stringResource(R.string.alert_any_time), SunWindow.DAYLIGHT to stringResource(R.string.alert_daylight),
                    SunWindow.GOLDEN_HOUR to stringResource(R.string.alert_golden), SunWindow.BLUE_HOUR to stringResource(R.string.alert_blue))) { sun = it }
                val note = when {
                    past -> R.string.alert_past
                    window -> when (opening) {
                        is OpeningAvailability.Available -> if (opening?.allowsSave(now, lead) == false) R.string.alert_reminder_passed else null
                        OpeningAvailability.WaitingForStation -> R.string.alert_waiting_station
                        OpeningAvailability.Unavailable -> R.string.alert_not_offered
                        OpeningAvailability.Held -> R.string.reminder_window_off
                        else -> null
                    }
                    else -> null
                } ?: R.string.alert_overdue.takeIf {
                    edit && reminderMoment != null && reminderMoment >= now && reminderMoment.minusSeconds(lead) < now &&
                        (!window || opening is OpeningAvailability.Available)
                }
                note?.let { Text(stringResource(it)) }
                if (initial.existing) {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text(stringResource(R.string.alert_switch), Modifier.weight(1f))
                        Switch(checked = enabled, onCheckedChange = { enabled = it })
                    }
                    TextButton(onClick = { onDelete(original.id) }) { Text(stringResource(R.string.alert_delete), color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !past && openingAllowsSave && (crossing == null || level != null), onClick = {
                val clock = Instant.now()
                if (lastSave != null && (if (window) lastSave < clock || opening?.allowsSave(clock, lead) != true else lastSave <= clock)) now = clock
                else if (!premium) onPremium()
                else onSave(draft)
            }) { Text(stringResource(R.string.alert_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.alert_cancel)) } },
    )
}
