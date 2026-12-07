package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import java.io.IOException
import kotlinx.coroutines.flow.map
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.data.TideDownloadState
import io.openwaters.slackwater.android.data.TidePreviewDownloads
import io.openwaters.slackwater.android.stations.StationListModel

/** When the controls offer "Download for offline use" while no download is running. */
internal enum class DownloadOffer {
    /** A page with no predictions to show. */
    ALWAYS,

    /**
     * A page showing a preview or provisional predictions: Slackwater fetches the rest on its own, so the button shows
     * only once the download is cancelled, as the way to resume it.
     */
    AFTER_CANCEL,

    /** A page whose predictions are complete. */
    NEVER,
}

@Composable
internal fun TideDownloadControls(
    id: StationId, model: StationListModel, reference: StationId? = null, includeAutomaticPending: Boolean = true,
    offer: DownloadOffer = DownloadOffer.ALWAYS,
) {
    val downloads = TidePreviewDownloads.get(LocalContext.current)
    val state by remember(downloads, id, includeAutomaticPending) {
        downloads.stationState(id, includeAutomaticPending)
    }.collectAsState(null)
    val cancelled by remember(downloads, id) { downloads.cancelled(id) }.collectAsState(false)
    val offerDownload = offer == DownloadOffer.ALWAYS || offer == DownloadOffer.AFTER_CANCEL && cancelled
    val open = LocalOpenDownloads.current
    val cancel: (suspend () -> Unit)? = if (reference == null) ({ downloads.cancel(id) }) else null
    TideDownloadEdits(state, model::launchEdit, {
        when {
            reference != null -> downloads.requestReference(reference)
            downloads.states.value[id] == null -> downloads.request(id)
            else -> downloads.retry(id)
        }
    }, cancel, open, waitingPage = true, offerDownload = offerDownload)
}

@Composable
internal fun TideDownloadEdits(state: TideDownloadState?, launch: (suspend () -> Unit) -> Unit,
                              request: suspend () -> Unit, cancel: (suspend () -> Unit)?,
                              openDownloads: (() -> Unit)? = null, waitingPage: Boolean = false,
                              offerDownload: Boolean = true) {
    var failed by remember { mutableStateOf(false) }
    fun edit(action: suspend () -> Unit) {
        launch {
            try {
                action()
                failed = false
            } catch (error: IOException) {
                failed = true
                throw error
            }
        }
    }
    if (failed) Text(stringResource(R.string.tide_download_edit_failed))
    TideDownloadActions(state, { edit(request) }, cancel?.let { action -> { edit(action) } }, openDownloads, waitingPage, offerDownload)
}

@Composable
internal fun TideDownloadActions(
    state: TideDownloadState?, request: () -> Unit, cancel: (() -> Unit)?,
    openDownloads: (() -> Unit)? = null, waitingPage: Boolean = false, offerDownload: Boolean = true,
) {
    // With no download running there is no status to show, and the button shows only where the caller offers it.
    if (state == null) {
        if (offerDownload) Button(onClick = request) { Text(stringResource(R.string.detail_download)) }
        return
    }
    val label = stringResource(when (state) {
        TideDownloadState.QUEUED -> if (waitingPage) R.string.card_download_queued else R.string.detail_queued
        TideDownloadState.DOWNLOADING -> R.string.gate_downloading
        TideDownloadState.WAITING_FOR_NETWORK -> if (waitingPage) R.string.gate_offline else R.string.tide_download_network
        TideDownloadState.DATA_SAVER -> R.string.tide_download_restricted
        TideDownloadState.WAITING_TO_RETRY -> if (waitingPage) R.string.card_download_retrying else R.string.gate_waiting
        TideDownloadState.RETRY -> R.string.gate_failed
    })
    if (waitingPage) Text(label, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    else Text(label)
    if (state == TideDownloadState.DOWNLOADING) LinearProgressIndicator()
    Row {
        if (state == TideDownloadState.RETRY) {
            TextButton(onClick = request) { Text(stringResource(R.string.table_sheet_retry)) }
        } else if (state == TideDownloadState.WAITING_TO_RETRY) {
            // Matches the online gate card's waiting state.
            TextButton(onClick = request) { Text(stringResource(R.string.gate_retry_now)) }
        }
        if (cancel != null) TextButton(onClick = cancel) { Text(stringResource(R.string.alert_cancel)) }
    }
    if (openDownloads != null) TextButton(onClick = openDownloads) { Text(stringResource(R.string.gate_all_downloads)) }
}

/** A preview's download state once its first value has arrived; [state] is null while no download runs. */
private class LoadedDownload(val state: TideDownloadState?)

/**
 * Detail §12.1.1, as #324 asks: a tide preview's download, compact in the alerts area so the tide details stay in
 * view. While it runs or waits its turn, the meter leads with one short, subdued line under it and Cancel beside it,
 * or under it when the line would be squeezed; a paused or failed one says why and how far the preview reaches. With no download running the notice is gone,
 * so it clears itself when the full model lands, leaving the date and, once cancelled, the button that resumes it.
 */
@Composable
internal fun TidePreviewDownload(id: StationId, zone: ZoneId, end: Instant) {
    val downloads = TidePreviewDownloads.get(LocalContext.current)
    val model = StationListModel.get(LocalContext.current)
    // One snapshot for the notice and the date, and nothing until it arrives, so a running download never opens on
    // the idle layout.
    val loaded by remember(downloads, id) { downloads.stationState(id).map(::LoadedDownload) }.collectAsState(null)
    val cancelled by remember(downloads, id) { downloads.cancelled(id) }.collectAsState(false)
    val state = (loaded ?: return).state
    if (state != null) TidePreviewDownloadNotice(state, model::launchEdit, { downloads.retry(id) }, { downloads.cancel(id) })
    if (state != TideDownloadState.QUEUED && state != TideDownloadState.DOWNLOADING) {
        Text(stringResource(R.string.detail_preview, DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(zone).format(end)),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (state == null && cancelled) TideDownloadEdits(null, model::launchEdit, {
        if (downloads.states.value[id] == null) downloads.request(id) else downloads.retry(id)
    }, null)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TidePreviewDownloadNotice(state: TideDownloadState, launch: (suspend () -> Unit) -> Unit,
                                       retry: suspend () -> Unit, cancel: suspend () -> Unit) {
    var failed by remember { mutableStateOf(false) }
    fun edit(action: suspend () -> Unit) = launch {
        try {
            action()
            failed = false
        } catch (error: IOException) {
            failed = true
            throw error
        }
    }
    val line = stringResource(when (state) {
        TideDownloadState.QUEUED, TideDownloadState.DOWNLOADING -> R.string.tide_download_compact
        TideDownloadState.WAITING_FOR_NETWORK -> R.string.gate_offline
        TideDownloadState.DATA_SAVER -> R.string.tide_download_restricted
        TideDownloadState.WAITING_TO_RETRY -> R.string.card_download_retrying
        TideDownloadState.RETRY -> R.string.gate_failed
    })
    Column(Modifier.fillMaxWidth().padding(top = 4.dp).testTag("chs-download-notice")) {
        // The meter moves only while the download runs; queued, paused or failed, it holds an empty track.
        val meter = Modifier.fillMaxWidth().testTag("chs-download-meter")
        if (state == TideDownloadState.DOWNLOADING) LinearProgressIndicator(meter)
        else LinearProgressIndicator(progress = { 0f }, modifier = meter)
        // The buttons sit beside the line while it keeps a readable width, and wrap under it, at the end, when they
        // would squeeze it: long translations and large text.
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, itemVerticalAlignment = Alignment.CenterVertically) {
            Text(line, Modifier.widthIn(min = 160.dp).weight(1f), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            // The buttons wrap as a pair, so Retry now never sits beside the line with Cancel alone under it.
            FlowRow(horizontalArrangement = Arrangement.End, itemVerticalAlignment = Alignment.CenterVertically) {
                when (state) {
                    TideDownloadState.RETRY -> TextButton(onClick = { edit(retry) }) { Text(stringResource(R.string.table_sheet_retry)) }
                    TideDownloadState.WAITING_TO_RETRY -> TextButton(onClick = { edit(retry) }) { Text(stringResource(R.string.gate_retry_now)) }
                    else -> {}
                }
                TextButton(onClick = { edit(cancel) }) { Text(stringResource(R.string.alert_cancel)) }
            }
        }
        if (failed) Text(stringResource(R.string.tide_download_edit_failed), style = MaterialTheme.typography.bodySmall)
    }
}
