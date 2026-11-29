package io.openwaters.slackwater.android.alerts

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.openwaters.slackwater.android.data.DeliveryPlanStore
import java.time.Instant
import kotlinx.coroutines.CancellationException

internal fun retainsScheduledAlarms(action: String?) =
    action == Intent.ACTION_TIMEZONE_CHANGED || action == Intent.ACTION_TIME_CHANGED ||
        action == AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED

class RescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED, AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
                val app = context.applicationContext
                background {
                    reschedule(intent.action, AlarmScheduler.get(app), refill = { keepDueBroadcasts ->
                        val access = ReminderAccessStore.get(app).current()
                        DeliveryPlanStore.get(app).refill(emptySet(), Instant.now(), access, keepDueBroadcasts)
                    }, retry = { ReminderSyncWorker.retry(app, emptySet()) })
                }
            }
        }
    }
}

/** A failed refill or sync leaves the retry job, which redoes both. */
internal suspend fun reschedule(
    action: String?, scheduler: AlarmScheduler, refill: suspend (keepDueBroadcasts: Boolean) -> Unit, retry: () -> Unit,
) {
    val refilled = try {
        refill(retainsScheduledAlarms(action))
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // The saved plan's alarms ahead are still worth installing now.
        Log.w("Slackwater", "Reminder plan not refilled; will retry", e)
        false
    }
    scheduler.syncOrRetryLater(alarmsCleared = action == Intent.ACTION_BOOT_COMPLETED)
    // A failed sync has queued the job already.
    if (!refilled) retry()
}
