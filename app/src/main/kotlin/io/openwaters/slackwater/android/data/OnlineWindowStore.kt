package io.openwaters.slackwater.android.data

import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.core.downloads.fillUnknownAxis
import io.openwaters.slackwater.android.core.downloads.isUnknownVector
import io.openwaters.slackwater.android.core.downloads.bearingsOpposed
import io.openwaters.slackwater.android.core.downloads.vectorPoint
import io.openwaters.slackwater.android.core.prediction.TimeSpan
import io.openwaters.slackwater.android.core.station.StationId
import java.io.IOException
import java.time.Duration
import java.time.Instant
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * One run of downloaded official predictions. A sample downloaded since CHS data model §4 keeps its full speed and
 * direction, or its speed alone when the direction is missing; one saved before keeps only its signed flood-axis speed.
 */
data class OnlineWindowBlock(
    val points: List<CurrentPoint>,
    val floodDirection: Double,
    val ebbDirection: Double,
) {
    init {
        require(points.isNotEmpty() && floodDirection.isFinite() && ebbDirection.isFinite())
        require(points.all { it.speedKnots.isFinite() && it.time.nano % 1_000_000 == 0 })
        require(points.zipWithNext().all { (a, b) -> a.time < b.time })
        require(points.all { it.magnitudeKnots.isFinite() && it.magnitudeKnots >= 0 && it.directionDegrees?.isFinite() != false })
    }

    val span get() = TimeSpan(points.first().time, points.last().time)

    internal fun record() = JSONObject()
        .put("times", JSONArray(points.map { point ->
            if (point.time.nano == 0) point.time.epochSecond else point.time.toEpochMilli() / 1000.0
        }))
        // A sample with unknown direction stores no axis speed, so an older build rejects the block rather than reading
        // its estimate, or a 0 at an end, as calm water.
        .put("speeds", JSONArray(points.map { if (it.isUnknownVector) JSONObject.NULL else it.speedKnots }))
        .put("floodDirection", floodDirection)
        .put("ebbDirection", ebbDirection)
        .apply {
            if (points.any { it.hasVector }) {
                // A null magnitude marks an axis-only sample: one saved before vectors were kept, or a calm one without a direction.
                put("magnitudes", JSONArray(points.map { if (it.hasVector) it.magnitudeKnots else JSONObject.NULL }))
                put("directions", JSONArray(points.map { it.directionDegrees ?: JSONObject.NULL }))
            }
        }
}

/** A sample with a downloaded direction or a measured speed whose direction is missing, not an axis-only one. */
private val CurrentPoint.hasVector get() = directionDegrees != null || isUnknownVector

class OnlineWindowStore(private val models: ModelStore) {
    suspend fun coverage(id: StationId): List<TimeSpan> {
        val record = (models.read(id, ModelKind.ONLINE_WINDOW) as? StoredModel.Ready)?.record ?: return emptyList()
        return readableBlocks(record).map { it.span }
    }

    suspend fun covers(id: StationId, span: TimeSpan) = coverage(id).any { span.start in it && span.end in it }

    suspend fun save(id: StationId, block: OnlineWindowBlock, today: Instant) {
        val cutoff = minOf(today.minus(Duration.ofDays(60)), block.span.start)
        models.update(id, ModelKind.ONLINE_WINDOW) { previous ->
            val record = when (previous) {
                is StoredModel.Ready -> previous.record
                StoredModel.Missing -> JSONObject()
                is StoredModel.Unavailable -> {
                    if (previous.reason != StoredModel.Unavailable.Reason.CORRUPT) {
                        throw IOException("Cannot update online window: ${previous.reason}")
                    }
                    JSONObject()
                }
            }
            val existing = if (previous is StoredModel.Ready) readableBlocks(record) else emptyList()
            val saved = normalize(existing + block, cutoff)
            for (key in listOf("times", "speeds", "floodDirection", "ebbDirection")) record.remove(key)
            record.put("blocks", JSONArray(saved.map { it.record() }))
        }
    }

    companion object {
        private fun readableBlocks(record: JSONObject): List<OnlineWindowBlock> = try {
            blocks(record)
        } catch (_: JSONException) {
            emptyList()
        } catch (_: IllegalArgumentException) {
            emptyList()
        } catch (_: java.time.DateTimeException) {
            emptyList()
        }

        internal fun blocks(record: JSONObject): List<OnlineWindowBlock> {
            val rows = if (record.has("blocks")) record.getJSONArray("blocks") else JSONArray().put(record)
            val decoded = (0 until rows.length()).mapNotNull { i ->
                try {
                    decodeBlock(rows.getJSONObject(i))
                } catch (_: JSONException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                } catch (_: ArithmeticException) {
                    null
                }
            }
            require(decoded.isNotEmpty() || rows.length() == 0)
            return normalize(decoded)
        }

        private fun decodeBlock(row: JSONObject): OnlineWindowBlock {
            val times = row.getJSONArray("times")
            val speeds = row.getJSONArray("speeds")
            require(times.length() == speeds.length())
            fun time(n: Int): Instant {
                val value = (times.get(n) as? Number ?: throw JSONException("Expected numeric sample time")).toString()
                return Instant.ofEpochMilli(value.toBigDecimal().movePointRight(3).longValueExact())
            }
            val flood = row.getDouble("floodDirection")
            val ebb = row.getDouble("ebbDirection")
            // A block saved before vectors were kept reads exactly as it was written.
            if (!row.has("magnitudes") && !row.has("directions")) {
                return OnlineWindowBlock((0 until times.length()).map { CurrentPoint(time(it), speeds.getDouble(it)) }, flood, ebb)
            }
            val magnitudes = row.getJSONArray("magnitudes")
            val directions = row.getJSONArray("directions")
            require(magnitudes.length() == times.length() && directions.length() == times.length())
            val points = (0 until times.length()).map { n ->
                val direction = if (directions.isNull(n)) null else directions.getDouble(n)
                if (magnitudes.isNull(n)) {
                    require(direction == null)
                    return@map CurrentPoint(time(n), speeds.getDouble(n))
                }
                val magnitude = magnitudes.getDouble(n)
                if (direction == null) {
                    // A measured speed with unknown direction stores no axis speed.
                    require(speeds.isNull(n) && magnitude > 0)
                    CurrentPoint(time(n), 0.0, magnitude, null, magnitudeIsKnown = true)
                } else CurrentPoint(time(n), speeds.getDouble(n), magnitude, direction)
            }
            return OnlineWindowBlock(fillUnknownAxis(points), flood, ebb)
        }

        // Later entries win overlapping timestamps and supply the bearings for the joined trace, except that a sample
        // without a direction never replaces one with a known direction, and a speed with unknown direction never
        // replaces an axis-only sample, which was paired with a direction when it was saved. A retained sample whose
        // direction is known is projected again onto those bearings, and an axis-only one changes sign if the flood
        // bearing turned past 90°, so one trace never joins projections onto different axes. Runs split at gaps over
        // 15 minutes.
        private fun normalize(blocks: List<OnlineWindowBlock>, cutoff: Instant = Instant.MIN): List<OnlineWindowBlock> {
            val samples = java.util.TreeMap<Instant, Pair<CurrentPoint, Int>>()
            blocks.forEachIndexed { index, block ->
                for (point in block.points) if (point.time >= cutoff) {
                    val held = samples[point.time]?.first
                    if (held != null && point.directionDegrees == null && (held.directionDegrees != null ||
                            (point.isUnknownVector && !held.isUnknownVector))) continue
                    samples[point.time] = point to index
                }
            }
            val result = mutableListOf<OnlineWindowBlock>()
            var points = mutableListOf<Pair<CurrentPoint, Int>>()
            var newest = -1
            fun close() {
                if (points.isEmpty()) return
                val block = blocks[newest]
                val axis = points.map { (point, index) ->
                    val direction = point.directionDegrees
                    val source = blocks[index]
                    when {
                        source.floodDirection == block.floodDirection && source.ebbDirection == block.ebbDirection -> point
                        direction != null -> vectorPoint(point.time, point.magnitudeKnots, direction, block.floodDirection, block.ebbDirection)
                        !point.isUnknownVector && point.speedKnots != 0.0 && bearingsOpposed(source.floodDirection, block.floodDirection) ->
                            CurrentPoint(point.time, -point.speedKnots)
                        else -> point
                    }
                }
                result += block.copy(points = fillUnknownAxis(axis))
                points = mutableListOf()
                newest = -1
            }
            for (entry in samples.values) {
                val previous = points.lastOrNull()?.first
                if (previous != null && Duration.between(previous.time, entry.first.time) > Duration.ofMinutes(15)) close()
                points += entry
                newest = maxOf(newest, entry.second)
            }
            close()
            return result
        }
    }
}
