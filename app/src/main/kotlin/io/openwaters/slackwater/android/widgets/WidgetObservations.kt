package io.openwaters.slackwater.android.widgets

import android.content.Context
import android.content.SharedPreferences
import io.openwaters.slackwater.TidePoint
import io.openwaters.slackwater.android.alerts.ReminderAccessStore
import io.openwaters.slackwater.android.alerts.activeAt
import io.openwaters.slackwater.android.core.downloads.ObservationGauge
import io.openwaters.slackwater.android.core.downloads.TideObservations
import io.openwaters.slackwater.android.core.downloads.freshAt
import io.openwaters.slackwater.android.core.downloads.latestTideStretch
import io.openwaters.slackwater.android.core.downloads.liveTideRun
import io.openwaters.slackwater.android.core.prediction.ChartModel
import io.openwaters.slackwater.android.core.prediction.PredictionResult
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.prediction.StationCapabilities
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.detail.DetailRecords
import java.io.IOException
import java.time.Instant
import java.time.format.DateTimeParseException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal const val WIDGET_OBSERVATIONS = "widget-observations"

/** The receiver can remove the last widget while an observation request is suspended. */
internal object WidgetCacheWrites {
    private var generation = 0L

    @Synchronized fun current() = generation

    @Synchronized fun clear(cache: SharedPreferences) {
        generation++
        cache.edit().clear().apply()
    }

    @Synchronized fun publish(expected: Long, write: () -> Unit) {
        if (expected == generation) write()
    }
}

internal data class WidgetLiveTide(val height: Double, val measuredAt: Instant?, val run: List<TidePoint>, val credit: List<String>)

private fun StationIdentity.widgetGauge(records: DetailRecords, fittedId: String?): ObservationGauge? = when {
    kind == StationKind.Tide -> records.metadata(this).observationGauge
    kind == StationKind.CanadianTide && chsObservationsAvailable && fittedId != null ->
        ObservationGauge.Chs(id.value.removePrefix("chs/"), fittedId)
    else -> null
}

/** Workers are serialized. Cache the newest stretch across restarts and decode it once per refresh. */
internal class WidgetObservations(
    context: Context,
    private val client: TideObservations = TideObservations(),
    private val premium: suspend (Instant) -> Boolean = { ReminderAccessStore.get(context).current().activeAt(it) },
    private val cache: SharedPreferences = context.getSharedPreferences(WIDGET_OBSERVATIONS, Context.MODE_PRIVATE),
    private val clock: () -> Instant = Instant::now,
    private val timeoutMillis: Long = 20_000,
) {
    private val generation = WidgetCacheWrites.current()
    private var accessUnavailable = false
    private val records = DetailRecords(context.assets)

    private data class Entry(val fetched: Instant, val quiet: Boolean, val points: List<TidePoint>, val credit: List<String>)
    private val used = mutableSetOf<String>()
    private val entries = mutableMapOf<String, Entry>()
    private val deadline = android.os.SystemClock.elapsedRealtime() + 120_000
    private var oldest: TidePoint? = null

    fun beginWidget() { oldest = null }

    private suspend fun allowed(): Boolean = try {
        premium(clock())
    } catch (_: IOException) {
        accessUnavailable = true
        false
    }

    suspend fun canPublish(): Boolean {
        val point = oldest ?: return true
        return allowed() && point.freshAt(clock())
    }

    // A nearest-station widget can move between gauges. Keep only this refresh's stations.
    fun discardUnused() {
        if (accessUnavailable) return
        val unused = cache.all.keys - used
        if (unused.isNotEmpty()) cache.edit().apply { unused.forEach { remove(it) } }.apply()
    }

    suspend fun read(station: StationIdentity, block: PredictionResult.Ready, now: Instant): WidgetLiveTide? {
        val model = block.chartModel as? ChartModel.Tide ?: return null
        val series = block.series as? PredictionSeries.Tide ?: return null
        if (block.station != station.id || !allowed()) return null
        val gauge = station.widgetGauge(records, block.fittedIwlsStationId) ?: return null
        if (gauge is ObservationGauge.Chs && block.capabilities != StationCapabilities.FITTED_TIDE) return null
        val entry = readings(gauge, now) ?: return null
        // A pre-credit cache still sets the request deadline but cannot supply a credited estimate.
        if (gauge is ObservationGauge.Stillwell && entry.credit.none(String::isNotBlank)) return null
        val latest = entry.points.lastOrNull() ?: return null
        if (!latest.freshAt(now) || !allowed() || !latest.freshAt(clock())) return null
        val measured = gauge is ObservationGauge.Chs
        val stretch = latestTideStretch(entry.points)
        val run = if (measured) stretch else liveTideRun(stretch, now, series.points.map { it.time }, model::height)
        val end = run.lastOrNull() ?: return null
        oldest = oldest?.takeIf { it.time <= latest.time } ?: latest
        return WidgetLiveTide(end.heightMetres, if (measured) end.time else null, run, entry.credit)
    }

    private fun cached(key: String, now: Instant): Entry? {
        entries[key]?.let { return it }
        val value = cache.all[key] ?: return null
        if (value !is String) {
            cache.edit().remove(key).apply()
            return null
        }
        try {
            val rows = JSONArray(value)
            val fetched = Instant.parse(rows.getString(0))
            val points = (1 until rows.length()).map {
                val row = rows.getJSONArray(it)
                TidePoint(Instant.parse(row.getString(0)), row.getDouble(1))
            }
            val metadata = rows.optJSONArray(1)?.optJSONObject(2)
            val credits = metadata?.getJSONArray("credit") ?: JSONArray()
            val credit = (0 until credits.length()).map { credits.getString(it) }
            val quiet = metadata?.getBoolean("quiet") ?: points.isEmpty()
            if (fetched <= now && points.all {
                    it.time in fetched.minusSeconds(7200 + 2700L)..fetched && kotlin.math.abs(it.heightMetres) <= Float.MAX_VALUE / 2.0
                } && points.zipWithNext().all { (a, b) -> a.time < b.time }) {
                return Entry(fetched, quiet, latestTideStretch(points, preserveMinuteEnds = true), credit).also { entries[key] = it }
            }
        } catch (_: JSONException) {
            // Unknown or damaged entries cannot be used as observations.
        } catch (_: DateTimeParseException) {
            // Treat an invalid timestamp as a cache miss.
        }
        cache.edit().remove(key).apply()
        return null
    }

    private suspend fun readings(gauge: ObservationGauge, now: Instant): Entry? {
        val key = when (gauge) {
            is ObservationGauge.Chs -> "chs/${gauge.code}/${gauge.fittedStationId}"
            is ObservationGauge.Stillwell -> "stillwell/${gauge.gauge}/${gauge.station}/${gauge.datum}"
        }
        used += key
        val saved = cached(key, now)
        if (saved != null && now < saved.fetched.plusSeconds(if (saved.quiet) 3600 else 1800)) return saved

        // Limit retry sleeps as well as individual attempts. Reserve worker time for local predictions.
        val budget = minOf(timeoutMillis, deadline - android.os.SystemClock.elapsedRealtime())
        if (budget <= 0 || !allowed()) return saved
        val response = withTimeoutOrNull(budget) { client.fetch(gauge, now.minusSeconds(7200), now) }
        val newest = response?.points?.lastOrNull()
        val previous = saved?.points?.lastOrNull()
        val quiet = newest?.freshAt(now) != true
        // A successful refresh can withdraw a reading by downgrading its quality flag.
        val keep = response == null && previous?.freshAt(now) == true
        val entry = when {
            keep -> requireNotNull(saved).copy(fetched = now, quiet = quiet)
            quiet -> Entry(now, true, emptyList(), emptyList())
            else -> Entry(now, false, latestTideStretch(requireNotNull(response).points, preserveMinuteEnds = true), response.attribution)
        }
        entries[key] = entry
        // The original reader consumes only time and height. Keep its array shape across rollback.
        val rows = JSONArray().put(now.toString())
        for (point in entry.points) rows.put(JSONArray().put(point.time.toString()).put(point.heightMetres))
        rows.optJSONArray(1)?.put(JSONObject().put("quiet", quiet).put("credit", JSONArray(entry.credit)))
        val encoded = rows.toString()
        WidgetCacheWrites.publish(generation) { cache.edit().putString(key, encoded).apply() }
        return entry
    }
}
