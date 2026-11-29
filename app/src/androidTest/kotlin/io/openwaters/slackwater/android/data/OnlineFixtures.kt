package io.openwaters.slackwater.android.data

import io.openwaters.slackwater.CurrentPoint
import java.time.Instant
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

/** A downloaded online sample of [axis] knots along the flood (positive) or ebb (negative) bearing. */
internal fun downloaded(time: Instant, axis: Double, flood: Double, ebb: Double): CurrentPoint =
    if (axis == 0.0) CurrentPoint(time, 0.0, 0.0, null, magnitudeIsKnown = true)
    else CurrentPoint(time, axis, abs(axis), if (axis > 0) flood else ebb)

/** A raw online block row whose samples are downloaded vectors along the flood or ebb bearing. */
internal fun JSONObject.asDownloaded(): JSONObject {
    val speeds = getJSONArray("speeds")
    val flood = getDouble("floodDirection")
    val ebb = getDouble("ebbDirection")
    val values = (0 until speeds.length()).map { speeds.getDouble(it) }
    return put("magnitudes", JSONArray(values.map { abs(it) }))
        .put("directions", JSONArray(values.map { if (it == 0.0) JSONObject.NULL else if (it > 0) flood else ebb }))
}
