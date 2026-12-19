package io.openwaters.slackwater.android.widgets

import android.content.Context
import android.content.SharedPreferences
import io.openwaters.slackwater.TidePoint
import io.openwaters.slackwater.android.alerts.ReminderAccessStore
import io.openwaters.slackwater.android.alerts.activeAt
import io.openwaters.slackwater.android.core.downloads.ObservationGauge
import io.openwaters.slackwater.android.core.downloads.TideObservations
import io.openwaters.slackwater.android.core.downloads.freshAt
import io.openwaters.slackwater.android.core.downloads.liveTideRun
import io.openwaters.slackwater.android.core.prediction.ChartModel
import io.openwaters.slackwater.android.core.prediction.PredictionResult
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.prediction.StationCapabilities
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.detail.DetailRecords
import java.time.Instant
import org.json.JSONArray

internal const val WIDGET_OBSERVATIONS = "widget-observations"

internal data class WidgetLiveTide(val height: Double, val measuredAt: Instant?, val run: List<TidePoint>)

private fun StationIdentity.widgetGauge(records: DetailRecords, fittedId: String?): ObservationGauge? = when {
    kind == StationKind.Tide -> records.metadata(this).observationGauge
    kind == StationKind.CanadianTide && chsObservationsAvailable && fittedId != null ->
        ObservationGauge.Chs(id.value.removePrefix("chs/"), fittedId)
    else -> null
}

/** Workers are serialized. Keep raw readings across process restarts so each size can use its own prediction. */
internal class WidgetObservations(
    context: Context,
    private val client: TideObservations = TideObservations(),
    private val premium: suspend (Instant) -> Boolean = { ReminderAccessStore.get(context).current().activeAt(it) },
    private val cache: SharedPreferences = context.getSharedPreferences(WIDGET_OBSERVATIONS, Context.MODE_PRIVATE),
) {
    private val records = DetailRecords(context.assets)

    private val used = mutableSetOf<String>()

    // A nearest-station widget can move between gauges. Keep only this refresh's stations.
    fun discardUnused() {
        val unused = cache.all.keys - used
        if (unused.isNotEmpty()) cache.edit().apply { unused.forEach { remove(it) } }.apply()
    }

    suspend fun read(station: StationIdentity, block: PredictionResult.Ready, now: Instant): WidgetLiveTide? {
        val model = block.chartModel as? ChartModel.Tide ?: return null
        val series = block.series as? PredictionSeries.Tide ?: return null
        if (block.station != station.id || !premium(now)) return null
        val gauge = station.widgetGauge(records, block.fittedIwlsStationId) ?: return null
        if (gauge is ObservationGauge.Chs && block.capabilities != StationCapabilities.FITTED_TIDE) return null
        val points = readings(gauge, now)
        val latest = points.lastOrNull()?.takeIf { it.freshAt(now) } ?: return null
        val run = liveTideRun(points, now, series.points.map { it.time }, model::height)
        val estimate = run.lastOrNull() ?: return null
        return if (gauge is ObservationGauge.Chs) WidgetLiveTide(latest.heightMetres, latest.time, run)
        else WidgetLiveTide(estimate.heightMetres, null, run)
    }

    private suspend fun readings(gauge: ObservationGauge, now: Instant): List<TidePoint> {
        val key = when (gauge) {
            is ObservationGauge.Chs -> "chs/${gauge.code}/${gauge.fittedStationId}"
            is ObservationGauge.Stillwell -> "stillwell/${gauge.gauge}/${gauge.station}/${gauge.datum}"
        }
        used += key
        val saved = cache.getString(key, null)?.let { JSONArray(it) }
        if (saved != null) {
            val fetched = Instant.parse(saved.getString(0))
            val points = (1 until saved.length()).map {
                val row = saved.getJSONArray(it)
                TidePoint(Instant.parse(row.getString(0)), row.getDouble(1))
            }
            val interval = if (points.isEmpty()) 3600L else 1800L
            if (now >= fetched && now < fetched.plusSeconds(interval)) return points
        }
        val points = client.read(gauge, now.minusSeconds(7200), now)?.points.orEmpty()
            .takeIf { it.lastOrNull()?.freshAt(now) == true }.orEmpty()
        val rows = JSONArray().put(now.toString())
        for (point in points) rows.put(JSONArray().put(point.time.toString()).put(point.heightMetres))
        cache.edit().putString(key, rows.toString()).apply()
        return points
    }
}
