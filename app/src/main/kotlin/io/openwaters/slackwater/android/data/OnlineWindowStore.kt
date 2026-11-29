package io.openwaters.slackwater.android.data

import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.core.downloads.fillUnknownAxis
import io.openwaters.slackwater.android.core.downloads.isAxisOnly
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

    /**
     * The block's runs of downloaded vectors ([vectors]) or of axis-only samples saved before vectors were kept. Only
     * vector runs are predictions; an axis-only run gives an approximate axis speed (CHS data model §4).
     */
    fun runs(vectors: Boolean): List<OnlineWindowBlock> {
        val result = mutableListOf<OnlineWindowBlock>()
        var run = mutableListOf<CurrentPoint>()
        fun close() {
            if (run.isNotEmpty()) result += copy(points = if (vectors) fillUnknownAxis(run) else run)
            run = mutableListOf()
        }
        for (point in points) if (point.isAxisOnly != vectors) run += point else close()
        close()
        return result
    }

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
                // A null magnitude marks an axis-only sample, saved before vectors were kept; a measured calm stores 0.
                put("magnitudes", JSONArray(points.map { if (it.hasVector) it.magnitudeKnots else JSONObject.NULL }))
                put("directions", JSONArray(points.map { it.directionDegrees ?: JSONObject.NULL }))
            }
        }
}

/** A sample with a downloaded direction or a measured speed, not an axis-only one. */
private val CurrentPoint.hasVector get() = !isAxisOnly

class OnlineWindowStore(private val models: ModelStore) {
    suspend fun coverage(id: StationId): List<TimeSpan> {
        val record = (models.read(id, ModelKind.ONLINE_WINDOW) as? StoredModel.Ready)?.record ?: return emptyList()
        // Axis-only samples are not coverage, so a download that holds only them is fetched again (CHS data model §4).
        return readableBlocks(record).flatMap { it.runs(vectors = true) }.map { it.span }
    }

    suspend fun covers(id: StationId, span: TimeSpan) = coverage(id).any { span.start in it && span.end in it }

    /** Spans held only by axis-only samples saved before vectors were kept. */
    suspend fun axisOnlyCoverage(id: StationId): List<TimeSpan> {
        val record = (models.read(id, ModelKind.ONLINE_WINDOW) as? StoredModel.Ready)?.record ?: return emptyList()
        return readableBlocks(record).flatMap { it.runs(vectors = false) }.map { it.span }
    }

    /** The stations with a saved online window. */
    suspend fun storedStations(): Set<StationId> = models.storedIds(ModelKind.ONLINE_WINDOW).toSet()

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
            // As iOS's axisOnlyOutside, a download replaces every older axis-only sample inside its span, holes included.
            val existing = (if (previous is StoredModel.Ready) readableBlocks(record) else emptyList()).mapNotNull { old ->
                val kept = old.points.filterNot { it.isAxisOnly && it.time in block.span }
                if (kept.isEmpty()) null else old.copy(points = kept)
            }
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

        /** The stored predictions: runs of downloaded vectors only. */
        internal fun vectorBlocks(record: JSONObject) = blocks(record).flatMap { it.runs(vectors = true) }

        /** Runs of axis-only samples saved before vectors were kept, for an approximate axis speed. */
        internal fun axisOnlyBlocks(record: JSONObject) = blocks(record).flatMap { it.runs(vectors = false) }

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
                    // An older axis-only sample, even one of exactly 0: its projection can't establish a slack.
                    require(direction == null)
                    return@map CurrentPoint(time(n), speeds.getDouble(n))
                }
                val magnitude = magnitudes.getDouble(n)
                if (direction == null) {
                    // A measured speed with unknown direction stores no axis speed; a measured calm stores its 0.
                    if (magnitude > 0) require(speeds.isNull(n)) else require(speeds.getDouble(n) == 0.0)
                    CurrentPoint(time(n), 0.0, magnitude, null, magnitudeIsKnown = true)
                } else CurrentPoint(time(n), speeds.getDouble(n), magnitude, direction)
            }
            return OnlineWindowBlock(fillUnknownAxis(points), flood, ebb)
        }

        // Later entries win overlapping timestamps and supply the bearings for the joined trace, except that a moving
        // speed without a direction, or an axis-only sample, never replaces one with a known direction; a newly
        // measured calm does. A newly measured speed with unknown direction replaces an axis-only sample at the same
        // time, and an axis-only sample inside a run of downloaded vectors no more than 15 minutes apart is dropped, as
        // iOS's vector block absorbs the axis-only samples it covers. A retained sample whose
        // direction is known is projected again onto those bearings, and an axis-only one changes sign if the flood
        // bearing turned past 90°, so one trace never joins projections onto different axes. Runs split at gaps over
        // 15 minutes.
        private fun normalize(blocks: List<OnlineWindowBlock>, cutoff: Instant = Instant.MIN): List<OnlineWindowBlock> {
            val samples = java.util.TreeMap<Instant, Pair<CurrentPoint, Int>>()
            blocks.forEachIndexed { index, block ->
                for (point in block.points) if (point.time >= cutoff) {
                    val held = samples[point.time]?.first
                    if (held != null && held.directionDegrees != null && (point.isUnknownVector || point.isAxisOnly)) continue
                    samples[point.time] = point to index
                }
            }
            // An axis-only sample between two downloaded vectors within 15 minutes of each other lies inside that download.
            val vectorTimes = samples.values.filter { !it.first.isAxisOnly }.map { it.first.time }
            samples.values.removeAll { (point, _) ->
                if (!point.isAxisOnly) return@removeAll false
                val slot = vectorTimes.binarySearch(point.time).let { if (it < 0) -it - 1 else it }
                val before = vectorTimes.getOrNull(slot - 1)
                val after = vectorTimes.getOrNull(slot)
                before != null && after != null && Duration.between(before, after) <= Duration.ofMinutes(15)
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
                        point.isAxisOnly && point.speedKnots != 0.0 && bearingsOpposed(source.floodDirection, block.floodDirection) ->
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
