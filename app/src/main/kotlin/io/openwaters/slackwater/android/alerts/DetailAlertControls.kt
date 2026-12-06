package io.openwaters.slackwater.android.alerts

import io.openwaters.slackwater.android.LocalDialogSession
import androidx.compose.ui.window.Dialog
import io.openwaters.slackwater.android.BuildConfig
import io.openwaters.slackwater.android.map.PremiumSheet
import io.openwaters.slackwater.android.R
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import io.openwaters.slackwater.android.core.planning.*
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.data.*
import io.openwaters.slackwater.android.premium.entitlementClock
import kotlinx.coroutines.launch

/** A rule's status string and, for "Scheduled through", its date. */
internal data class AlertStatus(@androidx.annotation.StringRes val text: Int, val through: java.time.Instant? = null)

internal fun AlertStatus.format(context: android.content.Context, time: (java.time.Instant) -> String): String =
    through?.let { context.getString(text, time(it)) } ?: context.getString(text)

/** Alerts §6 at 96567d88: the first thing that explains a quiet rule, in the contract's order. */
internal fun alertStatus(rule: AlertRule, plan: DeliveryPlan?, premium: Boolean, access: AlarmAccess): AlertStatus {
    val through = plan?.scheduledThrough?.get(rule.id)
    val state = plan?.states?.get(rule.id)
    return when {
        rule.heightNeedsReview -> AlertStatus(R.string.reminder_datum_changed)
        rule.slackNeedsReview -> AlertStatus(R.string.reminder_review)
        !rule.enabled -> AlertStatus(R.string.reminder_status_off)
        state == RuleState.UNAVAILABLE -> AlertStatus(R.string.alert_waiting_station)
        !premium -> AlertStatus(R.string.reminder_notifications_premium)
        !access.notificationsAllowed -> AlertStatus(R.string.reminder_notifications_blocked)
        state == RuleState.HELD -> AlertStatus(if (rule.windowWasOff) R.string.reminder_review else R.string.reminder_window_off)
        state == RuleState.NO_SLACK -> AlertStatus(R.string.reminder_no_slack)
        through == null -> AlertStatus(R.string.reminder_no_scheduled)
        !access.exactAllowed -> AlertStatus(R.string.reminder_inexact)
        else -> AlertStatus(R.string.reminder_through, through)
    }
}

@Composable
internal fun DetailAlertControls(
    heightUnits: HeightUnits,
    content: @Composable (List<AlertRule>, (AlertEditorDraft) -> Unit) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val rulesStore = remember { AlertRuleStore.get(context) }
    val scheduler = remember { AlarmScheduler.get(context) }
    val reconcile = remember { AlertReconciliation.get(context) }
    val scope = rememberCoroutineScope()
    val rules by remember { rulesStore.rules.retryAlertReads() }.collectAsState(emptyList())
    val entitlement by remember { ReminderAccessStore.get(context).changes.retryAlertReads() }.collectAsState(ReminderEntitlement.Free)
    val premium = entitlement.activeAt(entitlementClock(entitlement))
    val dialogSession = LocalDialogSession.current
    var editor by remember(dialogSession) { mutableStateOf<AlertEditorDraft?>(null) }
    var message by remember(dialogSession) { mutableStateOf<String?>(null) }
    var premiumOpen by remember(dialogSession) { mutableStateOf(false) }
    fun requestPremium() {
        if (BuildConfig.PREMIUM_ENABLED) premiumOpen = true
        else message = context.getString(R.string.reminder_save_premium)
    }
    val promptState = remember { context.getSharedPreferences("reminder_permission", 0) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        reconcile.foreground()
        message = if (!granted) context.getString(R.string.reminder_notify_blocked)
            else if (!scheduler.access().exactAllowed) context.getString(R.string.reminder_inexact_saved) else null
    }
    content(rules) { editor = it }
    editor?.let { draft ->
        AlertEditor(draft, premium, heightUnits, onSave = { rule ->
            scope.launch {
                val saved = try {
                    reconcile.save(rule, confirmHeight = draft.rule.heightNeedsReview)
                } catch (_: java.io.IOException) {
                    message = context.getString(R.string.reminder_write_failed)
                    return@launch
                }
                if (!saved) {
                    requestPremium()
                    return@launch
                }
                editor = null
                if (Build.VERSION.SDK_INT >= 33 &&
                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                    !promptState.getBoolean("requested", false)) {
                    promptState.edit().putBoolean("requested", true).apply()
                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    val access = scheduler.access()
                    message = when {
                        !access.notificationsAllowed -> context.getString(R.string.reminder_notify_blocked)
                        !access.exactAllowed -> context.getString(R.string.reminder_inexact_saved)
                        else -> null
                    }
                }
            }
        }, onDelete = { scope.launch { rulesStore.remove(it); editor = null } },
            onPremium = ::requestPremium, onDismiss = { editor = null })
    }
    if (premiumOpen) PremiumSheet { premiumOpen = false }
    message?.let { text ->
        AlertDialog(onDismissRequest = { message = null }, text = { Text(text) },
            confirmButton = { TextButton(onClick = { message = null }) { Text(context.getString(android.R.string.ok)) } })
    }
}

/** Settings' Alerts list (alerts §7.5): every saved rule with its status. A row opens the editor on that rule. */
@Composable
internal fun AlertsDialog(heightUnits: HeightUnits, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val catalog = remember { BundledStationCatalog(context.assets) }
    val scheduler = remember { AlarmScheduler.get(context) }
    val entitlement by remember { ReminderAccessStore.get(context).changes.retryAlertReads() }.collectAsState(ReminderEntitlement.Free)
    val premium = entitlement.activeAt(entitlementClock(entitlement))
    val plan by remember { DeliveryPlanStore.get(context).plan.retryAlertReads() }.collectAsState(null)
    DetailAlertControls(heightUnits) { rules, edit ->
        val rows by produceState<List<AlertRow>>(emptyList(), rules, premium, plan) {
            val access = scheduler.access()
            value = rules.map { rule ->
                // A rule whose station left the catalog still lists, under its id, so it can be deleted.
                val identity = (catalog.resolve(rule.stationId) as? StationResolution.Known)?.identity
                    ?: StationIdentity(rule.stationId, rule.stationId.value, "", 0.0, 0.0, StationKind.Retired)
                AlertRow(rule, identity, alertStatus(rule, plan, premium, access).format(context) { identity.timeLabel(it) })
            }
        }
        Dialog(onDismissRequest = close) {
            Surface { AlertsScreen(rows, heightUnits, onEdit = edit, onDismiss = close) }
        }
    }
}
