package io.openwaters.slackwater.android.data

import android.content.Context
import io.openwaters.slackwater.*
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.prediction.PredictionResult.Reason
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.database.HeightOffsetType
import io.openwaters.slackwater.database.Station as DatabaseStation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.Instant

class AndroidPredictionRepository(
    context: Context,
    private val models: ModelStore = ModelStore.get(context),
) : PredictionRepository {
    private val assets = context.applicationContext.assets
    private val catalog = BundledStationCatalog(assets)
    private val tides = BundledTideDatabase(assets)

    private fun rows(file: String): Map<String, JSONObject> =
        assets.open("slackwater/$file.json").bufferedReader().use { reader ->
            val array = JSONArray(reader.readText())
            (0 until array.length()).map(array::getJSONObject).associateBy { it.getString("id") }
        }

    private val currents = BundledCurrentRecords(assets)
    private val gates = BundledCurrentGates(assets)
    private val derived by lazy { rows("chs-gates") }

    /** Identifies only this station's inputs. Bounded previews and online cache blocks are never calendar sources. */
    internal suspend fun calendarSource(station: StationIdentity): String? {
        val id = station.id
        val reference: StationId
        val kind: ModelKind
        val catalogRecord: String
        when (station.kind) {
            StationKind.DerivedGate -> {
                val gate = derived[id.value] ?: return "missing-derived:${id.value}"
                reference = StationId(gate.getString("reference"))
                kind = ModelKind.TIDE
                catalogRecord = gate.toString()
            }
            StationKind.CanadianCurrent -> {
                val gate = gates.catalogRecord(id) ?: return "missing-current:${id.value}"
                reference = id
                kind = ModelKind.CURRENT
                catalogRecord = "${ChsCurrentFit.STAMP}:$gate"
            }
            StationKind.CanadianTide -> {
                reference = id
                kind = ModelKind.TIDE
                catalogRecord = ""
            }
            else -> return "${station.kind}:${id.value}"
        }
        val record = when (val stored = models.read(reference, kind)) {
            is StoredModel.Ready -> stored.record.toString()
            StoredModel.Missing -> "missing"
            is StoredModel.Unavailable -> if (stored.reason == StoredModel.Unavailable.Reason.UNREADABLE) return null else stored.reason.name
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("$catalogRecord\u0000$record".toByteArray(Charsets.UTF_8))
        return "${station.kind}:${reference.value}:" + android.util.Base64.encodeToString(digest, android.util.Base64.NO_WRAP)
    }

    override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose): PredictionResult =
        load(id, span, purpose, currentStepSeconds = 600.0)

    internal suspend fun currentAt(id: StationId, at: Instant): PredictionResult =
        load(id, TimeSpan(at, at), PredictionPurpose.DISPLAY, currentStepSeconds = 1.0)

    private suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose, currentStepSeconds: Double): PredictionResult =
        withContext(Dispatchers.IO) {
            try {
                val resolved = catalog.resolve(id)
                val item = when (resolved) {
                    is StationResolution.Live -> resolved.identity
                    is StationResolution.Successor -> (resolved.target as? StationResolution.Live)?.identity
                    else -> null
                } ?: return@withContext PredictionResult.Unavailable(Reason.UNKNOWN_STATION)
                val prediction = when (item.kind) {
                    StationKind.Tide -> bundledTide(item.id, span)
                    StationKind.Current -> bundledCurrent(item.id, span, currentStepSeconds)
                    StationKind.CanadianTide -> canadianTide(item.id, span, purpose)
                    StationKind.CanadianCurrent -> canadianCurrent(item.id, span, purpose, currentStepSeconds)
                    StationKind.DerivedGate -> if (StationCapabilities.DERIVED_TIMING.supports(purpose)) derivedGate(item.id, span)
                        else PredictionResult.Unavailable(Reason.UNSUPPORTED_PURPOSE)
                    else -> PredictionResult.Unavailable(Reason.UNKNOWN_STATION)
                }
                if (resolved !is StationResolution.Successor) prediction else when (prediction) {
                    is PredictionResult.Ready -> prediction.copy(successor = resolved)
                    is PredictionResult.Disjoint -> prediction.copy(blocks = prediction.blocks.map { it.copy(successor = resolved) })
                    is PredictionResult.Unavailable -> prediction
                }
            } catch (error: BadPrediction) {
                PredictionResult.Unavailable(error.reason)
            } catch (_: JSONException) {
                PredictionResult.Unavailable(Reason.INVALID_MODEL)
            } catch (_: IllegalArgumentException) {
                PredictionResult.Unavailable(Reason.INVALID_MODEL)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: IllegalStateException) {
                PredictionResult.Unavailable(Reason.INVALID_MODEL)
            } catch (_: java.time.DateTimeException) {
                PredictionResult.Unavailable(Reason.INVALID_MODEL)
            } catch (_: IOException) {
                PredictionResult.Unavailable(Reason.INVALID_MODEL)
            }
        }

    private fun bundledTide(id: StationId, span: TimeSpan): PredictionResult {
        val record = tides.station(id) ?: bad()
        val offsets = record.tideOffsets
        if (offsets == null) {
            val station = tideReference(record)
            return PredictionResult.Ready(id, span, record.attribution, StationCapabilities.HARMONIC_TIDE,
                EngineAdapter.tide(station, span), chartModel = ChartModel.Tide(subordinate = false, heights = station::heights))
        }
        val refRecord = tides.station(StationId(offsets.reference)) ?: bad()
        val station = tideSubordinate(record, tideReference(refRecord))
        return PredictionResult.Ready(id, span, record.attribution, StationCapabilities.SUBORDINATE_TIDE, EngineAdapter.tide(station, span),
            chartModel = subordinateChartModel(station, refRecord))
    }

    private fun bundledCurrent(id: StationId, span: TimeSpan, stepSeconds: Double): PredictionResult {
        val stationId = id.value.removePrefix("current:")
        val row = currents[stationId] ?: bad()
        val ref = row.optString("reference")
        val (capability, series, model) = if (ref.isEmpty()) {
            val station = currents.harmonic(stationId) ?: bad()
            Triple(StationCapabilities.HARMONIC_CURRENT, EngineAdapter.current(station, span, stepSeconds).copy(
                hasCrossAxis = (row.optJSONArray("minorConstituents")?.length() ?: 0) > 0 || row.optDouble("minorMeanFlow", 0.0) != 0.0,
            ), ChartModel.Current(station::speeds, station::events))
        } else {
            val station = row.subordinateCurrent(currents.harmonic(ref) ?: bad())
            Triple(StationCapabilities.SUBORDINATE_CURRENT, EngineAdapter.current(station, span, stepSeconds), ChartModel.Current(station::speeds, station::events))
        }
        return PredictionResult.Ready(id, span, "NOAA", capability, series, chartModel = model)
    }

    private suspend fun record(id: StationId, kind: ModelKind): JSONObject? = when (val stored = models.read(id, kind)) {
        is StoredModel.Ready -> stored.record
        StoredModel.Missing -> null
        is StoredModel.Unavailable -> bad()
    }

    private suspend fun canadianTide(id: StationId, span: TimeSpan, purpose: PredictionPurpose): PredictionResult {
        val stored = models.read(id, ModelKind.TIDE)
        if (stored is StoredModel.Ready) {
            val station = try {
                stored.record.fittedTide()
            } catch (_: JSONException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            if (station != null) return PredictionResult.Ready(id, span, "CHS", StationCapabilities.FITTED_TIDE,
                EngineAdapter.tide(station, span), chartModel = ChartModel.Tide(subordinate = false, heights = station::heights))
        }
        val preview = record(id, ModelKind.TIDE_PREVIEW)
            ?: bad(if (stored == StoredModel.Missing) Reason.MISSING_DOWNLOAD else Reason.INVALID_MODEL)
        if (!StationCapabilities.TIDE_PREVIEW.supports(purpose)) bad(Reason.UNSUPPORTED_PURPOSE)
        val samples = preview.getJSONArray("samples")
        val points = (0 until samples.length()).map {
            val sample = samples.getJSONObject(it)
            TidePoint(Instant.parse(sample.getString("time")), sample.getDouble("height"))
        }
        return BoundedPredictions.tide(id, span, points)
    }

    private suspend fun canadianCurrent(id: StationId, span: TimeSpan, purpose: PredictionPurpose, stepSeconds: Double): PredictionResult {
        val gate = gates[id] ?: bad()
        if (gate.online) {
            if (!StationCapabilities.ONLINE_CURRENT.supports(purpose)) bad(Reason.UNSUPPORTED_PURPOSE)
            val window = record(id, ModelKind.ONLINE_WINDOW) ?: bad(Reason.MISSING_DOWNLOAD)
            val covered = mutableListOf<PredictionResult.Ready>()
            for (block in OnlineWindowStore.blocks(window)) {
                when (val result = BoundedPredictions.current(id, span, block.points, block.floodDirection, block.ebbDirection)) {
                    is PredictionResult.Ready -> covered += result
                    is PredictionResult.Disjoint -> covered.addAll(result.blocks)
                    is PredictionResult.Unavailable -> if (result.reason != Reason.OUTSIDE_COVERAGE) return result
                }
            }
            val sorted = covered.sortedBy { it.coverage.start }
            if (sorted.isEmpty()) bad(Reason.OUTSIDE_COVERAGE)
            require(sorted.zipWithNext().all { (a,b) -> a.coverage.end < b.coverage.start })
            if (purpose in setOf(PredictionPurpose.QUERY, PredictionPurpose.WIDGET) && sorted.singleOrNull()?.coverage != span) bad(Reason.OUTSIDE_COVERAGE)
            return if (sorted.size == 1) sorted.single() else PredictionResult.Disjoint(sorted)
        }
        val model = record(id, ModelKind.CURRENT) ?: bad(Reason.MISSING_DOWNLOAD)
        val fit = gate.compatibleFit(model) ?: bad()
        if (!fit.capability.supports(purpose)) bad(Reason.UNSUPPORTED_PURPOSE)
        val station = CurrentStation(model.constants(), model.getDouble("floodDirection"),
            model.getDouble("ebbDirection"), model.getDouble("offset"))
        return PredictionResult.Ready(id, span, "CHS", fit.capability, EngineAdapter.current(station, span, stepSeconds), fit.slackBoundMinutes,
            chartModel = ChartModel.Current(station::speeds, station::events))
    }

    private suspend fun derivedGate(id: StationId, span: TimeSpan): PredictionResult {
        val gate = derived[id.value] ?: bad()
        val reference = StationId(gate.getString("reference"))
        val station = (record(reference, ModelKind.TIDE) ?: bad(Reason.MISSING_DOWNLOAD)).fittedTide()
        val high = gate.getLong("hwLagMinutes") * 60
        val low = gate.getLong("lwLagMinutes") * 60
        // Search past both ends too, so a span with no slack of its own still has its neighbours' phase, as iOS's
        // card reads its phase from 30 hours either side.
        val reach = DERIVED_PHASE_REACH.seconds
        val all = station.extremes(span.start.minusSeconds(reach + maxOf(high, low)), span.end.plusSeconds(reach - minOf(high, low)))
            .map { PredictionSeries.DerivedSlack(it.time.plusSeconds(if (it.kind == ExtremeKind.HIGH) high else low), it.kind) }
            .sortedBy { it.time }
        val series = PredictionSeries.Derived(all.filter { it.time in span },
            before = all.lastOrNull { it.time < span.start }, after = all.firstOrNull { it.time > span.end })
        return PredictionResult.Ready(id, span, reference.value, StationCapabilities.DERIVED_TIMING, series)
    }

    private class BadPrediction(val reason: Reason) : Exception()
    private fun bad(reason: Reason = Reason.INVALID_MODEL): Nothing = throw BadPrediction(reason)
}

/** [scale] multiplies the amplitudes and the datum offset, as [SubordinateTideKnots.REFERENCE_SCALE] asks. */
internal fun tideReference(record: DatabaseStation, scale: Double = 1.0): Station {
    require(record.tideOffsets == null)
    return Station(record.constituents.map { HarmonicConstituent(it.name, it.amplitude * scale, it.phase) }
        .also { require(it.isNotEmpty()) }, (record.chartDatumShift ?: 0.0) * scale,
        definitions = record.engineDefinitions(),
        nodeCorrections = engineNodeCorrections(record.nodeCorrections, record.nodeCorrectionsLatitude))
}

internal fun tideSubordinate(record: DatabaseStation, reference: Station): SubordinateTideStation {
    val offsets = requireNotNull(record.tideOffsets)
    val height = if (offsets.heightType == HeightOffsetType.RATIO) HeightOffset.Ratio(offsets.heightHigh, offsets.heightLow)
        else HeightOffset.Fixed(offsets.heightHigh, offsets.heightLow)
    return EngineAdapter.subordinateTide(reference, offsets.timeHigh, offsets.timeLow, height)
}

/** A subordinate tide's chart model, which finds its turns once for a loaded window from [reference]'s record (#247). */
internal fun subordinateChartModel(station: SubordinateTideStation, reference: DatabaseStation) =
    ChartModel.Tide(subordinate = true, turns = { from, to, known -> subordinateKnots(station, reference, from, to, known) },
        heights = station::heights)

internal fun subordinateKnots(station: SubordinateTideStation, reference: DatabaseStation, from: Instant, to: Instant,
                              known: SubordinateTideKnots? = null) =
    SubordinateTideKnots.find(station, tideReference(reference, SubordinateTideKnots.REFERENCE_SCALE),
        subordinateSearchesTwice(reference), from, to, known)

internal fun subordinateSearchesTwice(reference: DatabaseStation) =
    SubordinateTideKnots.searchesTwice(reference.constituents.map { it.name to it.amplitude },
        reference.constituentDefinitions.orEmpty().flatMap { d -> (listOf(d.name) + d.aliases).map { it to d.speed } }.toMap())

internal fun JSONObject.subordinateCurrent(reference: CurrentStation) = SubordinateCurrentStation(reference,
    getDouble("slackBeforeFloodOffset"), getDouble("slackBeforeEbbOffset"),
    getDouble("floodTimeOffset"), getDouble("ebbTimeOffset"),
    getDouble("floodSpeedRatio"), getDouble("ebbSpeedRatio"),
    optional("floodDirection"), optional("ebbDirection"))

private fun JSONObject.optional(key: String): Double? = if (isNull(key)) null else getDouble(key)
internal fun JSONObject.constants(key: String = "constituents"): List<HarmonicConstituent> {
    val array = getJSONArray(key)
    require(key != "constituents" || array.length() > 0)
    return (0 until array.length()).map {
        val c = array.getJSONObject(it)
        HarmonicConstituent(c.getString("name"), c.getDouble("amplitude"), c.getDouble("phase"))
    }
}

internal fun JSONObject.rotateLegacyM3() {
    val terms = optJSONArray("constituents") ?: return
    for (i in 0 until terms.length()) {
        val term = terms.optJSONObject(i) ?: continue
        if (term.optString("name") == "M3") term.put("phase", (term.getDouble("phase") + 180.0) % 360.0)
    }
}

internal fun JSONObject.fittedTide(): Station {
    val record = if (opt(ModelStore.VERSION_FIELD) == 1) JSONObject(toString()).apply { rotateLegacyM3() } else this
    return Station(record.constants(), record.getDouble("offset"))
}

internal fun JSONObject.currentStation(record: DatabaseStation, majorAxisOnly: Boolean = false) =
    CurrentStation(
        constants(), optional("floodDirection"), optional("ebbDirection"), getDouble("meanFlow"),
        if (majorAxisOnly || isNull("minorConstituents")) null else constants("minorConstituents"),
        if (majorAxisOnly) 0.0 else optional("minorMeanFlow") ?: 0.0, optional("azimuth"),
        definitions = record.engineDefinitions(),
        nodeCorrections = engineNodeCorrections(record.nodeCorrections, record.nodeCorrectionsLatitude),
    )

internal fun engineNodeCorrections(correction: DatabaseStation.NodeCorrections, latitude: Double?): NodeCorrections =
    when (correction) {
        DatabaseStation.NodeCorrections.IHO -> NodeCorrections.Iho
        DatabaseStation.NodeCorrections.SCHUREMAN -> NodeCorrections.Schureman
        DatabaseStation.NodeCorrections.FOREMAN -> NodeCorrections.Foreman(requireNotNull(latitude))
    }

private fun DatabaseStation.engineDefinitions(): List<ConstituentDefinition> = constituentDefinitions.orEmpty().map {
    ConstituentDefinition(it.name, it.speed, it.coefficients, it.aliases,
        it.members.map { member -> ConstituentDefinition.Member(member.name, member.factor) })
}
