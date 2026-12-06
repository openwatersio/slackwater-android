package io.openwaters.slackwater.android.map

import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.openwaters.slackwater.android.BuildConfig
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.data.*
import io.openwaters.slackwater.android.alerts.ReminderAccessStore
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import java.io.IOException
import java.time.Instant
import io.openwaters.slackwater.android.core.planning.allows
import kotlinx.coroutines.launch

internal val SpeedUnit.unitLabel get() = when (this) {
    SpeedUnit.KNOTS -> R.string.unit_knots
    SpeedUnit.KILOMETRES_PER_HOUR -> R.string.unit_kilometres_per_hour
    SpeedUnit.METRES_PER_SECOND -> R.string.unit_metres_per_second
}

@Composable
internal fun MapSettings(replay: (suspend () -> Unit)?, close: () -> Unit,
                         store: ReadingPreferencesStore = ReadingPreferencesStore.get(LocalContext.current)) {
    val context = LocalContext.current
    val reading by store.preferences.collectAsState(Result.success(ReadingPreferences()))
    val prefs = reading.getOrNull() ?: ReadingPreferences()
    val save = rememberSettingsEdit()
    var premiumOpen by rememberSaveable { mutableStateOf(false) }
    var alertsOpen by rememberSaveable { mutableStateOf(false) }
    var calendarsOpen by rememberSaveable { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, title = { Text(stringResource(R.string.settings_title)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(stringResource(R.string.map_tide_units), style = MaterialTheme.typography.titleSmall)
            for (choice in HeightUnits.entries) UnitOption(
                stringResource(if (choice == HeightUnits.IMPERIAL) R.string.spoken_feet else R.string.spoken_metres),
                prefs.heightUnits(LocalConfiguration.current.locales[0]) == choice
            ) { save { store.setHeightUnits(choice) } }
            Text(stringResource(R.string.map_current_units), style = MaterialTheme.typography.titleSmall)
            for (choice in SpeedUnit.entries) UnitOption(stringResource(choice.unitLabel), prefs.speedUnit == choice) {
                save { store.setSpeedUnit(choice) }
            }
            Text(stringResource(R.string.settings_set_format), style = MaterialTheme.typography.titleSmall)
            for (choice in SetFormat.entries) UnitOption(
                stringResource(if (choice == SetFormat.COMPASS) R.string.settings_compass else R.string.settings_degrees),
                prefs.setFormat == choice
            ) { save { store.setSetFormat(choice) } }
            ComfortCurrentControl(prefs, store)
            SlackWindowPreview(prefs.slackWindowKnots)
            Text(stringResource(R.string.settings_comfort_help), style = MaterialTheme.typography.bodySmall)
            val access = remember(context) { ReminderAccessStore.get(context) }
            val record by remember(access) { access.freeDayRecord.retryAlertReads() }.collectAsState(null)
            PremiumSettingsCard(prefs.showSky, purchased = record?.purchased,
                onSky = { show -> save {
                    if (!store.changeSkyVisibility(show) { access.current().allows(Instant.now()) }) premiumOpen = true
                } },
                onSupport = { premiumOpen = true }, onAlerts = { alertsOpen = true }, onCalendars = { calendarsOpen = true })
            io.openwaters.slackwater.android.shortcuts.PredictionShortcutsMenu()
            AboutSettingsLinks()
            var replaying by remember { mutableStateOf(false) }
            val replayEnabled = replay != null && !replaying
            Column(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).alpha(if (replayEnabled) 1f else 0.38f)
                    .clickable(enabled = replayEnabled,
                    role = Role.Button) {
                    if (replay != null) {
                        replaying = true
                        save {
                            try {
                                replay()
                            } finally {
                                replaying = false
                            }
                        }
                    }
                }.padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text(stringResource(R.string.tour_replay_title), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.tour_replay_subtitle), style = MaterialTheme.typography.bodySmall)
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.close)) } })
    if (alertsOpen) io.openwaters.slackwater.android.alerts.AlertsDialog(prefs.heightUnits(LocalConfiguration.current.locales[0])) { alertsOpen = false }
    if (calendarsOpen) io.openwaters.slackwater.android.calendars.StationCalendarsDialog(null) { calendarsOpen = false }
    if (premiumOpen) {
        if (BuildConfig.PREMIUM_ENABLED) PremiumSheet(onClose = { premiumOpen = false })
        else AlertDialog(onDismissRequest = { premiumOpen = false },
            text = { Text(stringResource(R.string.reminder_premium_required)) },
            confirmButton = { TextButton(onClick = { premiumOpen = false }) { Text(stringResource(R.string.close)) } })
    }
}

@Composable
private fun ComfortCurrentControl(prefs: ReadingPreferences, store: ReadingPreferencesStore) {
    val locale = LocalConfiguration.current.locales[0]
    val save = rememberSettingsEdit()
    val knots = prefs.slackWindowKnots
    Text(stringResource(R.string.settings_comfort_current), style = MaterialTheme.typography.titleSmall)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val display = if (knots == 0.0) stringResource(R.string.reminder_status_off)
            else String.format(locale, "%.1f %s", knots, stringResource(R.string.unit_knots))
        Text(display, Modifier.weight(1f))
        for (increase in listOf(false, true)) {
            val label = stringResource(if (increase) R.string.settings_increase else R.string.settings_decrease)
            IconButton(onClick = { save { store.stepComfortCurrent(increase) } },
                enabled = if (increase) knots < 10.0 else knots > 0.0,
                modifier = Modifier.semantics { contentDescription = label }) { Text(if (increase) "+" else "−") }
        }
    }
}

@Composable
internal fun rememberSettingsEdit(): (suspend () -> Unit) -> Unit {
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf(false) }
    if (failed) AlertDialog(onDismissRequest = { failed = false },
        text = { Text(stringResource(R.string.settings_save_error)) },
        confirmButton = { TextButton(onClick = { failed = false }) { Text(stringResource(R.string.close)) } })
    return { edit ->
        scope.launch {
            try { edit() } catch (error: IOException) {
                android.util.Log.w("Slackwater", "Could not apply reading preference", error)
                failed = true
            }
        }
    }
}

@Composable
private fun UnitOption(text: String, selected: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton, onClick = choose),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null)
        Text(text, Modifier.padding(start = 12.dp))
    }
}
