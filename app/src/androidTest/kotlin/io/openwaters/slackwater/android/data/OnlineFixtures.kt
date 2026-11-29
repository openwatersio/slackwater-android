package io.openwaters.slackwater.android.data

import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.core.downloads.vectorPoint
import java.time.Instant
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

/**
 * A downloaded online sample of |[axis]| knots setting along the flood (positive [axis]) or ebb (negative) bearing,
 * projected onto the flood line as the IWLS source does, so a gate whose ebb isn't the flood's reciprocal reads its
 * ebb at less than its full speed.
 */
internal fun downloaded(time: Instant, axis: Double, flood: Double, ebb: Double): CurrentPoint =
    if (axis == 0.0) CurrentPoint(time, 0.0, 0.0, null, magnitudeIsKnown = true)
    else vectorPoint(time, abs(axis), if (axis > 0) flood else ebb, flood, ebb)

/** A raw online block row whose `speeds` become downloaded vectors along the flood or ebb bearing, as [downloaded]. */
internal fun JSONObject.asDownloaded(): JSONObject {
    val speeds = getJSONArray("speeds")
    val flood = getDouble("floodDirection")
    val ebb = getDouble("ebbDirection")
    val points = (0 until speeds.length()).map { downloaded(Instant.EPOCH, speeds.getDouble(it), flood, ebb) }
    return put("speeds", JSONArray(points.map { it.speedKnots }))
        .put("magnitudes", JSONArray(points.map { it.magnitudeKnots }))
        .put("directions", JSONArray(points.map { it.directionDegrees ?: JSONObject.NULL }))
}
