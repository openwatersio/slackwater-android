package io.openwaters.slackwater.android.map

import android.content.Context
import android.util.LruCache
import io.openwaters.slackwater.*
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.map.*
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.data.*
import io.openwaters.slackwater.database.Station as DatabaseStation
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONException

data class StationMapPin(
    val station: StationIdentity,
    val state: MapPinState,
    val stations: List<StationIdentity> = listOf(station),
)

class StationMapModel(context: Context, private val models: ModelStore = ModelStore.get(context)) {
    private val context = context.applicationContext
    private val assets = this.context.assets
    private val catalog = BundledStationCatalog(assets)
    private val tides = BundledTideDatabase(assets)
    private val repository = AndroidPredictionRepository(context, models)
    private val fields by lazy { CurrentMapFieldSource(context, repository::currentAt) }
    internal suspend fun currentFields(at: Instant) = fields.evaluate(at)
    val revision = models.revision
    private val referenceEvents = ReferenceCurrentEvents()
    private val tideReferences = LruCache<String, Station>(512)
    private val currentReferences = LruCache<String, CurrentStation>(192)
    private val currentAxes = LruCache<String, CurrentStation>(192)
    private val ranks = ConcurrentHashMap<StationId, Double>()

    private val currents = BundledCurrentRecords(assets)
    private val gates = BundledCurrentGates(assets)

    suspend fun pins(
        bounds: PinBox, zoom: Double, filter: StationSeries?, selected: StationId?, at: Instant,
        prefs: ReadingPreferences = ReadingPreferences(),
    ): List<StationMapPin> = withContext(Dispatchers.Default) {
        val candidates = buildList {
            for (station in catalog.mapIdentities()) {
                currentCoroutineContext().ensureActive()
                // Restricted records in this catalog are tide gauges.
                if (filter != null && (station.series ?: StationSeries.Tide) != filter) continue
                if (station.id != selected && !bounds.contains(station.latitude, station.longitude)) continue
                add(PinCandidate(station, ranks.getOrPut(station.id) { readPinRecord(25.0) { rank(station) } }))
            }
        }
        val format = PinFormat(context, prefs)
        visibleStations(bounds, zoom, candidates, selected).map { candidate ->
            currentCoroutineContext().ensureActive()
            val station = candidate.station
            val stations = catalog.mapStationsAt(station).filter {
                filter == null || (it.series ?: StationSeries.Tide) == filter
            }
            pin(station, at, zoom >= PIN_READING_MIN_ZOOM, format).copy(stations = stations)
        }
    }

    /** Exactly [stations], each with its full reading, as the detail page's Nearby map shows them. */
    suspend fun pinsFor(stations: List<StationIdentity>, at: Instant, prefs: ReadingPreferences = ReadingPreferences()):
        List<StationMapPin> = withContext(Dispatchers.Default) {
        val format = PinFormat(context, prefs)
        stations.map { station ->
            currentCoroutineContext().ensureActive()
            pin(station, at, detailed = true, format)
        }
    }

    private suspend fun pin(station: StationIdentity, at: Instant, detailed: Boolean, format: PinFormat): StationMapPin =
        readPinRecord(StationMapPin(station, MapPinState())) {
            when (station.kind) {
                StationKind.Tide -> StationMapPin(station, bundledTide(station.id, at, detailed, format))
                StationKind.Current -> StationMapPin(station, bundledCurrent(station.id, at, detailed, format, referenceEvents))
                StationKind.Restricted, StationKind.Retired -> StationMapPin(station, MapPinState())
                else -> canadian(station, at, detailed, format)
            }
        }

    private inline fun <T> readPinRecord(fallback: T, read: () -> T): T = try {
        read()
    } catch (error: Exception) {
        when (error) {
            is CancellationException -> throw error
            is IllegalArgumentException, is IllegalStateException, is java.time.DateTimeException,
            is JSONException, is IOException -> fallback
            else -> throw error
        }
    }

    private fun rank(station: StationIdentity): Double = when (station.kind) {
        StationKind.Tide -> tides.station(station.id)?.let { record ->
            pinRank(record.tideOffsets != null, record.constituents.sumOf { it.amplitude })
        } ?: 25.0
        StationKind.Current -> currents.rank(station.id.value.removePrefix("current:")) ?: 25.0
        StationKind.CanadianTide, StationKind.CanadianCurrent -> 5.0
        StationKind.DerivedGate -> 19.0
        else -> 25.0
    }

    private fun bundledTide(id: StationId, at: Instant, detailed: Boolean, format: PinFormat): MapPinState {
        val record = tides.station(id) ?: return MapPinState()
        val offsets = record.tideOffsets
        if (offsets == null) {
            val station = tideModel(record)
            val range = tideRangeProxy(record.constituents.associate { it.name to it.amplitude })
            return tidePinState(at, detailed, range, station::heights, station::extremes, format::height)
        }
        val ref = tides.station(StationId(offsets.reference)) ?: return MapPinState()
        val station = tideSubordinate(record, tideModel(ref))
        return tidePinState(at, detailed, 0.0, station::heights, station::extremes, format::height)
    }

    private fun bundledCurrent(
        id: StationId, at: Instant, detailed: Boolean, format: PinFormat, cache: ReferenceCurrentEvents,
    ): MapPinState {
        val stationId = id.value.removePrefix("current:")
        val row = currents[stationId] ?: return MapPinState()
        val reference = row.optString("reference")
        if (reference.isEmpty()) {
            val station = currentModel(stationId) ?: return MapPinState()
            val points = station.speeds(at, at, 1.0)
            val vector = points.vectorAt(at, station.floodDirectionDegrees, station.ebbDirectionDegrees)
            return format.current(points.speedAt(at), station.floodDirectionDegrees, station.ebbDirectionDegrees, detailed,
                vector?.magnitudeKnots, vector?.directionDegrees)
        }
        val harmonic = currentModel(reference) ?: return MapPinState()
        val station = row.subordinateCurrent(harmonic)
        // The engine reduces a subordinate from its reference's major-axis crossings, including the slacks that the
        // reference's own events drop where it still runs across its axis. Its major-axis twin has exactly those
        // events; the engine's own axis events are internal (https://github.com/openwatersio/slackwater/issues/588).
        val events = cache.events(StationId(reference), at) { from, to ->
            requireNotNull(currentAxisModel(reference)).events(from, to)
        }
        val speed = subordinateCurrentSpeed(at, events, station) ?: station.speeds(at, at, 1.0).speedAt(at)
        return format.current(speed, station.floodDirectionDegrees, station.ebbDirectionDegrees, detailed)
    }

    private fun tideModel(record: DatabaseStation): Station =
        tideReferences.get(record.id) ?: tideReference(record).also { tideReferences.put(record.id, it) }

    private fun currentModel(id: String): CurrentStation? =
        currentReferences.get(id) ?: currents.harmonic(id)?.also { currentReferences.put(id, it) }

    private fun currentAxisModel(id: String): CurrentStation? =
        currentAxes.get(id) ?: currents.harmonic(id, majorAxisOnly = true)?.also { currentAxes.put(id, it) }

    private suspend fun canadian(station: StationIdentity, at: Instant, detailed: Boolean, format: PinFormat): StationMapPin {
        if (station.kind == StationKind.CanadianCurrent && gates[station.id]?.online == true) {
            return StationMapPin(station, MapPinState())
        }
        if (station.kind == StationKind.CanadianTide) {
            val model = (models.read(station.id, ModelKind.TIDE) as? StoredModel.Ready)?.record
            val harmonic = try {
                model?.fittedTide()
            } catch (_: JSONException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            if (model != null && harmonic != null) {
                val range = tideRangeProxy(model.constants().associate { it.name to it.amplitude })
                return StationMapPin(station, tidePinState(at, detailed, range, harmonic::heights, harmonic::extremes, format::height))
            }
        }
        val span = when (station.kind) {
            StationKind.CanadianCurrent -> TimeSpan(at, at)
            StationKind.CanadianTide -> TimeSpan(at.minusSeconds(15 * 3600), at.plusSeconds(30 * 3600))
            else -> cardSpan(at)
        }
        val result = repository.load(station.id, span, PredictionPurpose.DISPLAY)
        val ready = when (result) {
            is PredictionResult.Ready -> result.takeIf { at in it.coverage }
            is PredictionResult.Disjoint -> result.blocks.firstOrNull { at in it.coverage }
            is PredictionResult.Unavailable -> null
        } ?: return StationMapPin(station, MapPinState())
        val state = when (val series = ready.series) {
            is PredictionSeries.Current -> {
                val signed = series.points.speedAt(at)
                format.current(signed, series.floodBearing, series.ebbBearing, detailed)
            }
            is PredictionSeries.Tide -> {
                val rising = series.events.firstOrNull { it.time > at }?.let { it.kind == ExtremeKind.HIGH }
                    ?: series.rates.rateAt(at)?.let { it >= 0.0 } ?: return StationMapPin(station, MapPinState())
                val height = if (detailed) series.points.heightAt(at) else null
                val gaugeTurns = series.events.filter { it.time <= at.plusSeconds(15 * 3600) }
                tidePinReadout(rising, height, gaugeTurns, at, format::height)
            }
            is PredictionSeries.Derived -> MapPinState(when (derivedPhase(series, at)) {
                CardCurrentState.SLACK -> "slack"
                CardCurrentState.FLOODING -> "flood"
                CardCurrentState.EBBING -> "ebb"
                null -> "unknown"
            })
        }
        return StationMapPin(station, state)
    }
}

private class PinFormat(private val context: Context, private val prefs: ReadingPreferences) {
    private val locale = context.resources.configuration.locales[0]
    private val imperial = prefs.heightUnits(locale) == HeightUnits.IMPERIAL
    private val speedUnit = SpeedUnitKind.valueOf(prefs.speedUnit.name)
    fun height(value: Double): String = context.getString(R.string.card_value_unit, formatHeightValue(value, imperial, locale),
        context.getString(if (imperial) R.string.unit_feet else R.string.unit_metres))

    fun current(signed: Double?, flood: Double?, ebb: Double?, detailed: Boolean,
                magnitude: Double? = null, set: Double? = null): MapPinState =
        currentPinState(signed, flood, ebb, detailed, magnitude, set) { speed ->
            context.getString(R.string.card_value_unit, formatSpeedValue(speed, speedUnit, locale),
                context.getString(prefs.speedUnit.unitLabel))
        }
}
