package io.openwaters.slackwater.android.alerts

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.openwaters.slackwater.android.data.DeliveryPlanStore
import java.time.Instant
import kotlinx.coroutines.CancellationException

class RescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED, AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
                val app = context.applicationContext
                background {
                    reschedule(AlarmScheduler.get(app), refill = {
                        val access = ReminderAccessStore.get(app).current()
                        DeliveryPlanStore.get(app).refill(emptySet(), Instant.now(), access)
                    }, retry = { ReminderSyncWorker.retry(app) })
                }
            }
        }
    }
}

/**
 * The refill keeps a reminder whose time passed while no alarm held it, as at boot, and the sync sends it now while its
 * event is ahead (#249). A failed refill or sync leaves the retry job, which redoes both.
 */
internal suspend fun reschedule(scheduler: AlarmScheduler, refill: suspend () -> Unit, retry: () -> Unit) {
    val refilled = try {
        refill()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // The saved plan's alarms are still worth installing now.
        Log.w("Slackwater", "Reminder plan not refilled; will retry", e)
        false
    }
    scheduler.syncOrRetryLater()
    // A failed sync has queued the job already.
    if (!refilled) retry()
}
