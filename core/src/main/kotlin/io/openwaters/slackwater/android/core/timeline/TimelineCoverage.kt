package io.openwaters.slackwater.android.core.timeline

import io.openwaters.slackwater.android.core.prediction.PredictionRepository
import io.openwaters.slackwater.android.core.prediction.PredictionPurpose
import io.openwaters.slackwater.android.core.prediction.PredictionResult
import io.openwaters.slackwater.android.core.prediction.StationCapabilities
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import io.openwaters.slackwater.android.core.prediction.TimeSpan

/** An online chart needs one block covering the entire requested window, including its look-back. */
fun PredictionResult.onlineTimelineBlock(window: TimelineWindow): PredictionResult.Ready? {
    val blocks = when (this) {
        is PredictionResult.Ready -> listOf(this)
        is PredictionResult.Disjoint -> blocks
        is PredictionResult.Unavailable -> return null
    }
    return blocks.firstOrNull {
        it.capabilities == StationCapabilities.ONLINE_CURRENT &&
            it.coverage.start <= window.start && it.coverage.end >= window.end
    }
}

/** Preview input is the validated saved tide series loaded across its full sample span. */
fun PredictionResult.previewTimelineWindow(sessionNow: Instant): TimelineWindow? {
    if (this !is PredictionResult.Ready || capabilities != StationCapabilities.TIDE_PREVIEW ||
        previewSampleSpan != coverage || sessionNow !in coverage || coverage.start == coverage.end) return null
    return TimelineWindow(coverage.start, coverage.end)
}

/** Expand a repository slice before handing the preview to a fixed-window controller. */
suspend fun PredictionRepository.completeTimelinePreview(
    slice: PredictionResult.Ready,
    sessionNow: Instant,
): PredictionResult.Ready? {
    val saved = slice.previewSampleSpan ?: return null
    if (slice.capabilities != StationCapabilities.TIDE_PREVIEW || sessionNow !in saved) return null
    if (slice.previewTimelineWindow(sessionNow) != null) return slice
    val loaded = load(slice.station, saved, PredictionPurpose.DISPLAY) as? PredictionResult.Ready ?: return null
    return loaded.takeIf { it.previewTimelineWindow(sessionNow) != null }
}

/** A saved run can serve a partial day. Today's run must still reach the live reading. */
fun temporaryOnlineEnd(blocks: List<TimeSpan>, day: LocalDate, zone: ZoneId, now: Instant): Instant? {
    val window = TimelineWindow.fixed(day, zone)
    val midnight = day.atStartOfDay(zone).toInstant()
    val required = if (day == now.atZone(zone).toLocalDate()) now else midnight
    return blocks.firstOrNull {
        window.start in it && required in it && it.end > midnight && it.end < window.end
    }?.end
}
