package io.openwaters.slackwater.android.data

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.openwaters.slackwater.android.core.planning.AlertRule
import io.openwaters.slackwater.android.core.planning.AlertTrigger
import io.openwaters.slackwater.android.core.planning.SunWindow
import io.openwaters.slackwater.android.core.station.StationCatalog
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationResolution
import java.io.IOException
import java.io.File
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

// Each element is the original JSON text of one rule. Rewriting a neighboring
// rule must preserve even whitespace and escape sequences in an unreadable one.
private val rulesKey = stringPreferencesKey("alertRules")
private fun Preferences.records(): List<String> {
    val raw = this[rulesKey] ?: return emptyList()
    try {
        val rows = JSONArray(raw)
        return List(rows.length()) { index ->
            rows.get(index) as? String ?: throw IOException("Invalid stored alert rule list")
        }
    } catch (e: JSONException) {
        throw IOException("Invalid stored alert rule list", e)
    }
}

class AlertRuleStore private constructor(private val data: DataStore<Preferences>, private val catalog: StationCatalog) {
    val rules: Flow<List<AlertRule>> = data.data.map { prefs ->
        prefs.records().mapNotNull(::decodeAlertRule)
    }.distinctUntilChanged()

    /**
     * Whether the stored rules changed: saving a rule exactly as stored writes nothing and returns false. A save
     * [byUser] settles a slack review and records the comfort current setting, [thresholdKnots], that a window alert
     * was chosen under (alerts §6).
     */
    suspend fun upsert(rule: AlertRule, byUser: Boolean = false, thresholdKnots: Double? = null): Boolean =
        save(rule, heightConfirmed = false, byUser, thresholdKnots)

    /** A user-entered height is measured against the selected station's current datum. */
    suspend fun confirmHeight(rule: AlertRule, heightM: Double, byUser: Boolean = false): Boolean {
        val crossing = requireNotNull(rule.trigger as? AlertTrigger.TideCrossing)
        return save(rule.copy(trigger = crossing.copy(heightM = heightM)), heightConfirmed = true, byUser, null)
    }

    private suspend fun save(rule: AlertRule, heightConfirmed: Boolean, byUser: Boolean, thresholdKnots: Double?): Boolean {
        val resolution = catalog.resolve(rule.stationId)
        return edit { rows ->
            val index = rows.indexOfFirst { decodeAlertRule(it)?.id == rule.id }
            val previous = rows.getOrNull(index)?.let(::decodeAlertRule)
            val chosen = if (byUser) rule.saved(thresholdKnots, previous) else rule
            val review = chosen.trigger is AlertTrigger.TideCrossing && !heightConfirmed &&
                (chosen.heightNeedsReview || previous?.heightNeedsReview == true)
            val updated = chosen.copy(enabled = chosen.enabled && !review, heightNeedsReview = review)
            val saved = if (resolution is StationResolution.Successor) updated.onSuccessor(resolution) else updated
            if (index < 0) rows.add(saved.encode()) else rows[index] = saved.encode()
        }
    }

    suspend fun remove(id: UUID) = edit { rows -> rows.removeAll { decodeAlertRule(it)?.id == id } }

    /**
     * Applies one reconciliation pass to the rules it read: [review] marks a window alert for review and switches it
     * off, [expired] removes a rule. A rule edited since [snapshot] was read is left for the next pass, and
     * [stillDue] confirms a review against the settings as they stand under the same lock that guards their writes.
     */
    suspend fun applyPass(
        snapshot: List<AlertRule>, review: Set<UUID>, expired: Set<UUID>, stillDue: suspend (AlertRule) -> Boolean = { true },
    ) = edit { rows ->
        val read = snapshot.associateBy { it.id }
        val iterator = rows.listIterator()
        while (iterator.hasNext()) {
            val rule = decodeAlertRule(iterator.next()) ?: continue
            if (read[rule.id] != rule) continue
            if (rule.id in expired) iterator.remove()
            else if (rule.id in review && stillDue(rule)) iterator.set(rule.copy(slackNeedsReview = true, enabled = false).encode())
        }
    }

    /** Records that a review notice was posted, unless the rule has been saved since. */
    suspend fun markReviewNotified(id: UUID) = edit { rows ->
        val index = rows.indexOfFirst { decodeAlertRule(it)?.id == id }
        val rule = rows.getOrNull(index)?.let(::decodeAlertRule) ?: return@edit
        if (rule.slackNeedsReview) rows[index] = rule.copy(reviewNotified = true).encode()
    }

    /** Whether [change] altered the stored rules. */
    private suspend fun edit(change: suspend (MutableList<String>) -> Unit): Boolean = alertInputLock.withLock {
        var changed = false
        data.edit { prefs ->
            val previous = prefs.records()
            val next = previous.toMutableList().also { change(it) }
            changed = next != previous
            if (changed) prefs[rulesKey] = JSONArray(next).toString()
        }
        changed
    }

    companion object {
        private var shared: AlertRuleStore? = null

        @Synchronized
        fun get(context: Context): AlertRuleStore {
            val app = context.applicationContext
            return shared ?: open(
                File(app.noBackupFilesDir, "alerts.preferences_pb"), BundledStationCatalog(app.assets),
                CoroutineScope(SupervisorJob() + Dispatchers.IO),
            ).also { shared = it }
        }

        internal fun open(file: File, catalog: StationCatalog, scope: CoroutineScope): AlertRuleStore {
            val successors = object : DataMigration<Preferences> {
                override suspend fun shouldMigrate(currentData: Preferences) = currentData.contains(rulesKey)

                override suspend fun migrate(currentData: Preferences): Preferences {
                    val rows = currentData.records()
                    val moved = rows.map { raw ->
                        val rule = decodeAlertRule(raw) ?: return@map raw
                        val successor = catalog.resolve(rule.stationId) as? StationResolution.Successor ?: return@map raw
                        rule.onSuccessor(successor).encode()
                    }
                    if (rows == moved) return currentData
                    return currentData.toMutablePreferences().apply { this[rulesKey] = JSONArray(moved).toString() }
                }

                override suspend fun cleanUp() = Unit
            }
            val data = PreferenceDataStoreFactory.create(migrations = listOf(successors), scope = scope) { file }
            return AlertRuleStore(data, catalog)
        }
    }
}

private fun AlertRule.encode(): String = JSONObject().apply {
    put("version", 1)
    put("id", id.toString())
    put("stationID", stationId.value)
    put("once", once?.toString())
    put("lead", leadSeconds)
    put("sun", sun?.name)
    put("enabled", enabled)
    put("heightNeedsReview", heightNeedsReview)
    if (slackNeedsReview) put("slackNeedsReview", true)
    if (windowWasOff) put("windowWasOff", true)
    if (reviewNotified) put("reviewNotified", true)
    val type = when (val t = trigger) {
        AlertTrigger.SlackWindowOpens -> "slackWindowOpens"
        AlertTrigger.Slack -> "slack"
        AlertTrigger.Eclipse -> "eclipse"
        is AlertTrigger.CurrentPeak -> {
            put("flood", t.flood)
            "currentPeak"
        }
        is AlertTrigger.TideExtreme -> {
            put("high", t.high)
            put("ofDay", t.ofDay)
            "tideExtreme"
        }
        is AlertTrigger.TideCrossing -> {
            put("heightM", t.heightM)
            put("rising", t.rising)
            "tideCrossing"
        }
    }
    put("trigger", type)
}.toString()

private val commonFields = setOf("version", "id", "stationID", "trigger", "once", "lead", "sun", "daylightOnly", "enabled", "heightNeedsReview",
    "slackNeedsReview", "windowWasOff", "reviewNotified")

private fun decodeAlertRule(raw: String): AlertRule? {
    try {
        val row = JSONObject(raw)
        if (row.get("version") != 1) return null
        fun boolean(key: String) = row.get(key) as Boolean
        fun optionalBoolean(key: String) = row.has(key) && boolean(key)
        val type = row.get("trigger") as String
        val fields = when (type) {
            "currentPeak" -> setOf("flood")
            "tideExtreme" -> setOf("high", "ofDay")
            "tideCrossing" -> setOf("heightM", "rising")
            else -> emptySet()
        }
        if (row.keys().asSequence().any { it !in commonFields && it !in fields }) return null
        val trigger = when (type) {
            "slackWindowOpens" -> AlertTrigger.SlackWindowOpens
            "slack" -> AlertTrigger.Slack
            "eclipse" -> AlertTrigger.Eclipse
            "currentPeak" -> AlertTrigger.CurrentPeak(boolean("flood"))
            "tideExtreme" -> AlertTrigger.TideExtreme(boolean("high"), optionalBoolean("ofDay"))
            "tideCrossing" -> AlertTrigger.TideCrossing((row.get("heightM") as Number).toDouble(), boolean("rising"))
            else -> return null
        }
        val sun = (row.opt("sun") as String?)?.let(SunWindow::valueOf)
            ?: if (optionalBoolean("daylightOnly")) SunWindow.DAYLIGHT else null
        val lead = when (val seconds = row.get("lead")) {
            is Int -> seconds.toLong()
            is Long -> seconds
            else -> return null
        }
        return AlertRule(
            id = UUID.fromString(row.get("id") as String), stationId = StationId(row.get("stationID") as String),
            trigger = trigger, once = (row.opt("once") as String?)?.let(Instant::parse),
            leadSeconds = lead, sun = sun, enabled = boolean("enabled"),
            heightNeedsReview = optionalBoolean("heightNeedsReview"),
            slackNeedsReview = optionalBoolean("slackNeedsReview"), windowWasOff = optionalBoolean("windowWasOff"),
            reviewNotified = optionalBoolean("reviewNotified"),
        )
    } catch (_: JSONException) {
        return null
    } catch (_: IllegalArgumentException) {
        return null
    } catch (_: ClassCastException) {
        return null
    } catch (_: DateTimeParseException) {
        return null
    }
}
