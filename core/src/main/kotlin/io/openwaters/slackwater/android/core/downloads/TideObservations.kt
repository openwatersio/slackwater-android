package io.openwaters.slackwater.android.core.downloads

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import io.openwaters.slackwater.TidePoint
import io.openwaters.slackwater.iwls.ChsChunk
import io.openwaters.slackwater.iwls.HttpUrlConnectionTransport
import io.openwaters.slackwater.iwls.IwlsClient
import io.openwaters.slackwater.iwls.IwlsException
import io.openwaters.slackwater.iwls.IwlsTransport
import java.io.IOException
import java.net.URI
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface ObservationGauge {
    data class Stillwell(val gauge: String, val station: String, val datum: String) : ObservationGauge
    data class Chs(val code: String, val fittedStationId: String? = null) : ObservationGauge
}

data class ObservedTide(val points: List<TidePoint>, val attribution: List<String>)

class TideObservations(private val transport: IwlsTransport = HttpUrlConnectionTransport(timeoutMillis = 15_000)) {
    private val iwls = IwlsClient(transport)
    private val chsLock = Mutex()
    private data class Handle(val code: String, val id: String, val series: String?)
    private var chsHandle: Handle? = null

    suspend fun read(gauge: ObservationGauge, from: Instant, to: Instant): ObservedTide? =
        fetch(gauge, from, to)?.takeIf { it.points.isNotEmpty() }

    /** Null means a temporary failure. An empty result invalidates a previously accepted gauge. */
    suspend fun fetch(gauge: ObservationGauge, from: Instant, to: Instant): ObservedTide? =
        withContext(Dispatchers.IO) {
            try {
                when (gauge) {
                    is ObservationGauge.Stillwell -> stillwell(gauge, from, to)
                    is ObservationGauge.Chs -> chs(gauge, from, to)
                } ?: rejected
            } catch (_: IOException) {
                null
            } catch (_: JsonParseException) {
                null
            } catch (_: IwlsException.Transient) {
                null
            } catch (error: IwlsException.Permanent) {
                // The client decides whether to retry. Only a withdrawn endpoint invalidates a past reading.
                if (withdrawn.any { error.message == "HTTP $it" }) rejected else null
            }
        }

    private suspend fun stillwell(gauge: ObservationGauge.Stillwell, from: Instant, to: Instant): ObservedTide? {
        if (!stillwellId.matches(gauge.gauge)) return null
        val document = get("$STILLWELL/stations/${gauge.gauge}/levels?start=$from&end=$to&units=meters&step=raw")
            ?: return null
        val body = document.objectOrNull() ?: throw IOException("Invalid Stillwell response")
        val station = body.get("station")?.objectOrNull() ?: throw IOException("Missing Stillwell station")
        if (station.string("id") != gauge.gauge || station.string("tide_station") != gauge.station ||
            body.string("datum") != gauge.datum || body.string("frame") != "gauge" ||
            body.string("status") == "offline") return null
        val attribution = body.array("attribution")?.mapNotNull { it.stringOrNull()?.takeIf(String::isNotBlank) }.orEmpty()
        if (attribution.isEmpty()) return null
        val rows = body.array("levels") ?: throw IOException("Missing Stillwell levels")
        val points = readings(rows, from, to, "time", "level") {
            it.string("flag") in stillwellFlags
        }
        return ObservedTide(points, attribution)
    }

    private suspend fun chs(gauge: ObservationGauge.Chs, from: Instant, to: Instant): ObservedTide? {
        if (!chsCode.matches(gauge.code)) return null
        val (handle, body) = chsData(gauge, ChsChunk(from, to)) ?: return null
        val rows = JsonParser.parseString(body).takeIf(JsonElement::isJsonArray)?.asJsonArray
            ?: throw IOException("Expected an IWLS array")
        val points = readings(rows, from, to, "eventDate", "value") {
            it.string("qcFlagCode") == CHS_QUALITY_CHECKED &&
                (handle.series == null || it.string("timeSeriesId") == handle.series)
        }
        return ObservedTide(points, emptyList())
    }

    private suspend fun chsData(gauge: ObservationGauge.Chs, window: ChsChunk): Pair<Handle, String>? = chsLock.withLock {
        repeat(2) {
            val handle = chsHandle?.takeIf { it.code == gauge.code } ?: chsId(gauge.code) ?: return@withLock null
            if (gauge.fittedStationId != null && (handle.id != gauge.fittedStationId || handle.series.isNullOrBlank())) return@withLock null
            try {
                return@withLock handle to iwls.waterLevelObservations(handle.id, window)
            } catch (error: IwlsException.Permanent) {
                // The IWLS client exposes the HTTP status only in the exception message.
                if (error.message != "HTTP 404") throw error
                chsHandle = null
            }
        }
        null
    }

    private suspend fun chsId(code: String): Handle? {
        val rows = JsonParser.parseString(iwls.observationStation(code))
            .takeIf(JsonElement::isJsonArray)?.asJsonArray
            ?: throw IOException("Expected an IWLS array")
        val row = rows.mapNotNull(JsonElement::objectOrNull).singleOrNull { it.string("code") == code } ?: return null
        val operating = row.get("operating")?.takeIf(JsonElement::isJsonPrimitive)?.asJsonPrimitive
        if (operating?.isBoolean != true || !operating.asBoolean) return null
        val series = row.array("timeSeries")?.mapNotNull { it.objectOrNull() }
            ?.filter { it.string("code") == "wlo" }.orEmpty()
        if (series.size != 1) return null
        val id = row.string("id")?.takeIf(chsHandleId::matches) ?: return null
        return Handle(code, id, series.single().string("id")).also { chsHandle = it }
    }

    private suspend fun get(url: String): JsonElement? {
        val response = transport.get(URI.create(url).toURL())
        if (response.status in withdrawn) return null
        if (response.status != 200) throw IOException("HTTP ${response.status}")
        return JsonParser.parseString(response.body ?: throw IOException("Empty Stillwell response"))
    }

    private companion object {
        val withdrawn = setOf(404, 410, 451)
        val rejected = ObservedTide(emptyList(), emptyList())
        const val STILLWELL = "https://api.openwaters.io/water-levels"
        // A live feed can contain unchecked readings. See https://www.tides.gc.ca/en/web-services-offered-canadian-hydrographic-service
        const val CHS_QUALITY_CHECKED = "1"
        val stillwellFlags = setOf("good", "preliminary")
        val stillwellId = Regex("[A-Za-z0-9_-]+/[A-Za-z0-9_-]+")
        val chsCode = Regex("[0-9]{5}")
        val chsHandleId = Regex("[A-Za-z0-9_-]+")
    }
}

private fun readings(
    rows: JsonArray,
    from: Instant,
    to: Instant,
    timeField: String,
    heightField: String,
    keep: (JsonObject) -> Boolean,
): List<TidePoint> {
    val levels = sortedMapOf<Instant, TidePoint>()
    for (entry in rows) {
        val row = entry.objectOrNull()?.takeIf(keep) ?: continue
        val text = row.string(timeField) ?: continue
        val time = try { OffsetDateTime.parse(text).toInstant() } catch (_: DateTimeParseException) { continue }
        val value = row.get(heightField)?.takeIf(JsonElement::isJsonPrimitive)?.asJsonPrimitive
        val height = value?.takeIf { it.isNumber }?.asDouble ?: continue
        // The renderer stores the centre and span of the plot as floats.
        // Match LiveLevels.swift: a later accepted row at the same instant is a correction.
        if (time in from..to && abs(height) <= Float.MAX_VALUE / 2.0) levels[time] = TidePoint(time, height)
    }
    return levels.values.toList()
}

private fun JsonElement.objectOrNull(): JsonObject? = takeIf(JsonElement::isJsonObject)?.asJsonObject
private fun JsonElement.stringOrNull(): String? =
    takeIf(JsonElement::isJsonPrimitive)?.asJsonPrimitive?.takeIf { it.isString }?.asString

private fun JsonObject.string(key: String): String? = get(key)?.stringOrNull()
private fun JsonObject.array(key: String): JsonArray? = get(key)?.takeIf(JsonElement::isJsonArray)?.asJsonArray
