package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import io.openwaters.slackwater.android.BuildConfig
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.StationDialogContent
import io.openwaters.slackwater.android.alerts.ReminderAccessStore
import io.openwaters.slackwater.android.alerts.activeAt
import io.openwaters.slackwater.android.core.planning.allows
import io.openwaters.slackwater.android.data.ReadingPreferencesStore
import io.openwaters.slackwater.android.data.RotaryChart
import io.openwaters.slackwater.android.data.retryAlertReads
import io.openwaters.slackwater.android.map.PremiumSheet
import io.openwaters.slackwater.android.map.rememberSettingsEdit
import io.openwaters.slackwater.android.premium.entitlementClock
import io.openwaters.slackwater.android.rememberStationDialog
import java.time.Instant
import kotlinx.coroutines.flow.map

/**
 * The view a station's detail draws (current charts §10, premium): null where it offers no switch, at a station that
 * is not rotary or in a build without Premium; the stored choice while Premium is active; and the curve otherwise,
 * with the choice kept for when Premium returns.
 */
internal fun rotaryChartView(rotary: Boolean, premiumBuild: Boolean, premium: Boolean, chosen: RotaryChart): RotaryChart? =
    when {
        !rotary || !premiumBuild -> null
        premium -> chosen
        else -> RotaryChart.CURVE
    }

/** What [rememberRotaryChart] gives the detail: the view to draw, or null for no switch, and how to pick one. */
internal class RotaryChartState(val view: RotaryChart?, val choose: (RotaryChart) -> Unit)

/**
 * The rotary chart view for this station through the shared Premium lookup, the one the alerts and printable tables
 * use. Picking the hodograph without Premium opens the Premium sheet and leaves the curve, and picking it with Premium
 * stores the choice for every rotary station.
 */
@Composable
internal fun rememberRotaryChart(rotary: Boolean, fallback: RotaryChart): RotaryChartState {
    val context = LocalContext.current.applicationContext
    val access = remember { ReminderAccessStore.get(context) }
    val store = remember { ReadingPreferencesStore.get(context) }
    // Until the entitlement is read the curve shows, so a lapsed Premium never flashes the hodograph.
    val entitlement by remember { access.changes.retryAlertReads() }.collectAsState(null)
    val premium = entitlement?.let { it.activeAt(entitlementClock(it)) } == true
    // Read from the store here rather than the list model's copy, which its busy background work can hold back for
    // seconds after a choice while a rotary station's week is still loading.
    val stored by remember { store.preferences.map { it.getOrNull()?.rotaryChart } }.collectAsState(null)
    val chosen = stored ?: fallback
    var premiumOpen by rememberStationDialog(false)
    val save = rememberSettingsEdit()
    if (premiumOpen) StationDialogContent { PremiumSheet { premiumOpen = false } }
    return RotaryChartState(rotaryChartView(rotary, BuildConfig.PREMIUM_ENABLED, premium, chosen)) { chart ->
        save { if (!store.changeRotaryChart(chart) { access.current().allows(Instant.now()) }) premiumOpen = true }
    }
}

/** The curve and hodograph switch at a rotary station. [choose] opens the Premium sheet when it cannot switch. */
@Composable
internal fun RotaryChartSwitch(view: RotaryChart, choose: (RotaryChart) -> Unit) {
    val choices = RotaryChart.entries
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().testTag("rotaryChartSwitch")) {
        choices.forEachIndexed { index, choice ->
            SegmentedButton(
                selected = view == choice,
                onClick = { if (view != choice) choose(choice) },
                shape = SegmentedButtonDefaults.itemShape(index, choices.size),
                modifier = Modifier.testTag("rotaryChart-${choice.stored}"),
            ) {
                Text(stringResource(if (choice == RotaryChart.CURVE) R.string.detail_chart_curve else R.string.detail_chart_hodograph))
            }
        }
    }
}
