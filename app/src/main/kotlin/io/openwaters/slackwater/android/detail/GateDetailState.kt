package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.prediction.TimeSpan
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.timeline.TimelineWindow
import io.openwaters.slackwater.android.data.*
import io.openwaters.slackwater.android.stations.StationDownloadStatus
import io.openwaters.slackwater.android.stations.onlineDownloadStatus
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The last local anchor for which the entire strip fits inside this one saved block. */
internal fun coveredThrough(spans: List<TimeSpan>, window: TimelineWindow, zone: ZoneId): LocalDate? {
    val block = spans.firstOrNull { window.start in it && window.end in it } ?: return null
    return block.end.minus(TimelineWindow.forward).atZone(zone).toLocalDate()
}

internal val LocalOpenDownloads = staticCompositionLocalOf<(() -> Unit)?> { null }

@Composable
internal fun onlineCoverage(id: StationId, revision: Long) = onlineCoverageOrNull(id, revision).orEmpty()

@Composable
internal fun onlineCoverageOrNull(id: StationId, revision: Long): List<TimeSpan>? {
    val context = LocalContext.current
    val store = remember(context) { OnlineWindowStore(ModelStore.get(context)) }
    val spans by produceState<List<TimeSpan>?>(null, id, revision) {
        value = withContext(Dispatchers.IO) { store.coverage(id) }
    }
    return spans
}

/**
 * The last local day the saved predictions serve. Where the gate has a known [end] after today's midnight (scrubber
 * §4.2 at slackwater-ios 8ae73ec) and the block holding today's window reaches it, that is the last day the end
 * reaches into, whether it cuts today's window or a later one: each page up to it opens, cut at the end, and nothing
 * past it exists to run out. A block that has grown past the end while a later end waits for its retry still serves
 * through the end in force.
 */
internal fun savedThrough(spans: List<TimeSpan>, today: LocalDate, zone: ZoneId, end: Instant? = null): LocalDate? {
    if (end != null && end > today.atStartOfDay(zone).toInstant()) {
        val start = TimelineWindow.fixed(today, zone).start
        if (spans.any { start in it && end in it }) return end.minusNanos(1).atZone(zone).toLocalDate()
    }
    return coveredThrough(spans, TimelineWindow.fixed(today, zone), zone)
        ?: spans.lastOrNull { it.start <= today.atStartOfDay(zone).toInstant() }
            ?.end?.minus(TimelineWindow.forward)?.atZone(zone)?.toLocalDate()
}

@Composable
internal fun OnlineValidity(through: LocalDate?, today: LocalDate) {
    if (through == null) return
    val locale = LocalConfiguration.current.locales[0]
    val monthDay = remember(locale) {
        DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(locale, "MMMd"), locale)
    }
    Text(if (through < today) stringResource(R.string.gate_expired)
        else stringResource(R.string.detail_network_missing, through.format(monthDay)))
}

@Composable
internal fun OnlineGateValidity(downloads: OnlineGateDownloads, id: StationId, today: LocalDate, zone: ZoneId, saved: List<TimeSpan>, displayEnd: Instant?) {
    val online by downloads.online.collectAsState()
    val states by downloads.weekStates.collectAsState()
    val ends by downloads.knownEnds.collectAsState()
    val scope = rememberCoroutineScope()
    val open = LocalOpenDownloads.current
    val state = states[id to today]
    Card {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.gate_offline_available), style = MaterialTheme.typography.titleMedium)
            // A linked day can have a usable strip before today's longer look-back finishes downloading.
            val through = displayEnd?.minusNanos(1)?.atZone(zone)?.toLocalDate()
                ?: savedThrough(saved, today, zone, ends[id])
            OnlineValidity(through, today)
            Text(stringResource(R.string.gate_offline_expectation))
            TextButton(enabled = online && (state != OnlineDownloadState.DOWNLOADING || open != null), onClick = {
                if (state == OnlineDownloadState.DOWNLOADING) open?.invoke()
                else scope.launch { downloads.fetch(id, today, manual = true) }
            }) {
                Text(stringResource(when (state) {
                    OnlineDownloadState.DOWNLOADING -> R.string.gate_all_downloads
                    OnlineDownloadState.WAITING_TO_RETRY -> R.string.gate_retry_now
                    OnlineDownloadState.FAILED -> R.string.gate_retry
                    else -> if (online) R.string.gate_update else R.string.gate_connect
                }))
            }
        }
    }
}

@Composable
internal fun OnlineGateStatus(downloads: OnlineGateDownloads, id: StationId, day: LocalDate,
                             today: LocalDate, zone: ZoneId, revision: Long, online: Boolean,
                             explanation: @Composable () -> Unit = {}, retry: () -> Unit, now: () -> Unit) {
    val states by downloads.weekStates.collectAsState()
    val ends by downloads.knownEnds.collectAsState()
    val through = savedThrough(onlineCoverage(id, revision), today, zone, ends[id])
    val state = states[id to day]
    val open = LocalOpenDownloads.current
    val queued by remember(downloads, id, day) { downloads.queuedWeek(id, day) }.collectAsState(false)
    val status = onlineDownloadStatus(state, queued, online)
    val isActive = status == StationDownloadStatus.Downloading || status == StationDownloadStatus.Queued
    val (title, action) = when {
        status == StationDownloadStatus.Failed -> R.string.gate_failed to R.string.gate_retry
        !online || status == StationDownloadStatus.Offline -> R.string.gate_offline to R.string.gate_connect
        isActive -> requireNotNull(status.label) to R.string.gate_all_downloads
        status == StationDownloadStatus.Retrying -> R.string.gate_waiting to R.string.gate_retry_now
        through != null && through < today -> R.string.gate_expired to R.string.gate_download
        else -> R.string.detail_download to R.string.gate_download
    }
    Card {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            if (status == StationDownloadStatus.Downloading) LinearProgressIndicator()
            if (!isActive) {
                Text(stringResource(R.string.detail_no_week) + " " + day.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)))
                explanation()
                Text(stringResource(if (online) R.string.gate_expectation else R.string.gate_expectation_offline))
                if (status == StationDownloadStatus.Retrying) Text(stringResource(R.string.gate_retry_expectation))
                if (title != R.string.gate_expired) OnlineValidity(through, today)
            }
            Row {
                TextButton(enabled = online && (!isActive || open != null), onClick = {
                    if (isActive) open?.invoke() else retry()
                }) { Text(stringResource(action)) }
                TextButton(onClick = now) { Text(stringResource(R.string.chart_return)) }
            }
        }
    }
}

@Composable
internal fun OnlineEdgeStatus(downloads: OnlineGateDownloads, id: StationId, day: LocalDate) {
    val online by downloads.online.collectAsState()
    val states by downloads.weekStates.collectAsState()
    val queued by remember(downloads, id, day) { downloads.queuedWeek(id, day) }.collectAsState(false)
    val status = onlineDownloadStatus(states[id to day], queued, online)
    Text(stringResource(when {
        !online || status == StationDownloadStatus.Offline -> R.string.gate_offline
        status == StationDownloadStatus.Failed -> R.string.gate_failed
        status == StationDownloadStatus.Retrying -> R.string.gate_waiting
        else -> status?.label ?: R.string.detail_download
    }), Modifier.testTag("onlineEdgeStatus"))
    if (status == StationDownloadStatus.Downloading) LinearProgressIndicator()
}
