package io.openwaters.slackwater.android.stations

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.station.currentGateZone
import io.openwaters.slackwater.android.data.OnlineDownloadState
import io.openwaters.slackwater.android.data.OnlineGateDownloads
import io.openwaters.slackwater.android.data.TideDownloadState
import io.openwaters.slackwater.android.data.TidePreviewDownloads
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class StationDownloadStatus(val label: Int?, val spoken: Int = requireNotNull(label), val inReading: Boolean = false) {
    Downloading(R.string.gate_downloading, R.string.card_download_spoken, inReading = true),
    Queued(R.string.card_download_queued, R.string.card_queued_spoken, inReading = true),
    Retrying(R.string.card_download_retrying, R.string.card_retrying_spoken, inReading = true),
    Offline(R.string.card_not_downloaded, R.string.card_offline_spoken),
    DataSaver(R.string.tide_download_restricted),
    Expired(R.string.gate_expired),
    NotQueued(null, R.string.card_not_queued_spoken),
    NotDownloaded(R.string.card_not_downloaded, R.string.card_not_downloaded_spoken),
    Failed(R.string.card_download_failed, R.string.card_download_failed_spoken),
}

@Composable
internal fun stationDownloadStatus(station: StationIdentity, now: Instant): StationDownloadStatus? {
    val context = LocalContext.current
    val tide = remember(context) { TidePreviewDownloads.get(context) }
    val id = station.id
    val onlineGate = if (station.kind == StationKind.CanadianCurrent) {
        produceState<Boolean?>(null, tide, id) { value = withContext(Dispatchers.IO) { !tide.isCurrentWork(id) } }.value
    } else false
    if (onlineGate == null) return null
    if (onlineGate) {
        val downloads = remember(context) { OnlineGateDownloads.get(context) }
        val day = now.atZone(station.currentGateZone()).toLocalDate()
        val states by downloads.weekStates.collectAsState()
        val online by downloads.online.collectAsState()
        val queued by remember(downloads, id, day) { downloads.queuedWeek(id, day) }.collectAsState(false)
        return onlineDownloadStatus(states[id to day], queued, online) ?: idleDownloadStatus(online)
    }
    val state by remember(tide, id) { tide.stationState(id) }.collectAsState(null)
    val paused by tide.networkPause.collectAsState()
    return when (state) {
        TideDownloadState.DOWNLOADING -> StationDownloadStatus.Downloading
        TideDownloadState.QUEUED -> StationDownloadStatus.Queued
        TideDownloadState.WAITING_TO_RETRY -> StationDownloadStatus.Retrying
        TideDownloadState.WAITING_FOR_NETWORK -> StationDownloadStatus.Offline
        TideDownloadState.DATA_SAVER -> StationDownloadStatus.DataSaver
        TideDownloadState.RETRY -> StationDownloadStatus.Failed
        null -> idleDownloadStatus(paused != TideDownloadState.WAITING_FOR_NETWORK)
    }
}

private fun idleDownloadStatus(online: Boolean) =
    if (online) StationDownloadStatus.NotQueued else StationDownloadStatus.NotDownloaded

internal fun onlineDownloadStatus(state: OnlineDownloadState?, queued: Boolean, online: Boolean): StationDownloadStatus? = when {
    state == OnlineDownloadState.OFFLINE || (!online && (queued || state in activeOnlineDownloads)) -> StationDownloadStatus.Offline
    queued -> StationDownloadStatus.Queued
    state == OnlineDownloadState.DOWNLOADING -> StationDownloadStatus.Downloading
    state == OnlineDownloadState.WAITING_TO_RETRY -> StationDownloadStatus.Retrying
    state == OnlineDownloadState.FAILED -> StationDownloadStatus.Failed
    else -> null
}

private val activeOnlineDownloads = setOf(OnlineDownloadState.DOWNLOADING, OnlineDownloadState.WAITING_TO_RETRY)
