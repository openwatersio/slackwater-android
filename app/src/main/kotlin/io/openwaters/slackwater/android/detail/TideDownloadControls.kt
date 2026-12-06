package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.layout.Row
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
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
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
