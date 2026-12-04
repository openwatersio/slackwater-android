package io.openwaters.slackwater.android

import io.openwaters.slackwater.android.shortcuts.ShortcutKind
import io.openwaters.slackwater.android.shortcuts.ShortcutRequest
import io.openwaters.slackwater.android.shortcuts.ShortcutPublisher
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
import io.openwaters.slackwater.android.detail.isWebsiteLink
import io.openwaters.slackwater.android.detail.openInBrowser
import io.openwaters.slackwater.android.calendars.CalendarRepository
import io.openwaters.slackwater.android.premium.PremiumStore
import io.openwaters.slackwater.android.alerts.AlertDestination
import io.openwaters.slackwater.android.stations.StationPage
import io.openwaters.slackwater.android.stations.StationListModel
import java.time.Instant
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.*
import io.openwaters.slackwater.android.data.OnlineGateDownloads
import io.openwaters.slackwater.android.data.automaticFitCandidates
import io.openwaters.slackwater.android.data.automaticOnlineCandidates
import io.openwaters.slackwater.android.downloads.BackgroundDownloads
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import io.openwaters.slackwater.android.detail.DetailRecords
import io.openwaters.slackwater.android.core.station.StationId
import android.os.Bundle
import androidx.lifecycle.repeatOnLifecycle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.res.stringResource
import io.openwaters.slackwater.android.data.ReadingPreferences
import io.openwaters.slackwater.android.data.ReadingPreferencesStore
import io.openwaters.slackwater.android.data.TidePreviewDownloads
import io.openwaters.slackwater.android.data.AlertReconciliation
import io.openwaters.slackwater.android.stations.StationsHome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    internal companion object {
        // Instrumented UI tests exercise real native downloads only against their bounded test regions.
        internal var automaticChartDownloads = true
        // Takes a slackwater.xyz link the app can't open and says whether a browser took it; tests record the link here.
        internal var browser: (Context, Uri) -> Boolean = ::openInBrowser
    }

    private data class DetailDestination(val station: StationId, val event: Instant?)
    private var destination by mutableStateOf<DetailDestination?>(null)
    private val records by lazy { DetailRecords(assets) }
    private var linkLoad: Job? = null
    private var badLink by mutableStateOf(false)
    // A link still resolving, and whether one has opened a station: either keeps the first-run tour off its own station.
    internal var linkPending by mutableStateOf(false)
        private set
    private var linkOpened by mutableStateOf(false)
    private var linkGeneration = 0
    private var navigationEpoch = 0
    private var dialogSession by mutableIntStateOf(0)

    private fun opened(station: StationId, event: Instant?, restoring: Boolean) {
        if (!restoring) dialogSession++
        destination = DetailDestination(station, event)
        linkOpened = true
        StationListModel.get(this).tour.handOff(station)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDestination(intent)
    }

    private fun handleDestination(intent: Intent, restoring: Boolean = false, created: Boolean = false) {
        if (intent.action == Intent.ACTION_VIEW) {
            val link = intent.data
            linkPending = true
            val generation = ++linkGeneration
            val epoch = navigationEpoch
            val prior = linkLoad
            linkLoad = lifecycleScope.launch {
                try {
                    prior?.join()
                    if (epoch != navigationEpoch) return@launch
                    val resolved = link?.let { withContext(Dispatchers.IO) { records.destination(it) } }
                    if (epoch != navigationEpoch) return@launch
                    if (resolved == null) {
                        if (link != null && isWebsiteLink(link) && browser(this@MainActivity, link)) {
                            // Created only to carry this link: leave nothing over the caller, and no task in Recents
                            // that would open the browser again. A newer link still resolving keeps the activity.
                            if (created && generation == linkGeneration) { if (isTaskRoot) finishAndRemoveTask() else finish() }
                            // An activity that stays must not give the same link away again when it is recreated.
                            else if (this@MainActivity.intent === intent) setIntent(Intent(this@MainActivity, MainActivity::class.java))
                        } else if (link?.let { io.openwaters.slackwater.android.detail.internalStationId(it) } == null) badLink = true
                    } else {
                        badLink = false
                        setIntent(intent)
                        opened(resolved.first, resolved.second, restoring)
                    }
                } finally {
                    // A newer link may be resolving; only the latest clears the flag.
                    if (generation == linkGeneration) linkPending = false
                }
            }
            return
        }
        navigationEpoch++
        linkLoad?.cancel()
        badLink = false
        linkGeneration++
        linkPending = false
        setIntent(intent)
        val alert = AlertDestination.read(intent)
        if (alert != null) opened(alert.station, alert.event, restoring) else {
            if (destination != null) dialogSession++
            destination = null
        }
        if (intent.action == CalendarContract.ACTION_HANDLE_CUSTOM_EVENT) {
            setResult(if (destination == null) RESULT_CANCELED else RESULT_OK)
        }
    }

    override fun onStart() {
        super.onStart()
        TidePreviewDownloads.get(applicationContext).activityStarted()
        AlertReconciliation.get(this).foreground()
        CalendarRepository.get(this).foreground()
        // A purchase, refund or lapse made elsewhere reaches the saved record here.
        PremiumStore.foreground(this)
    }

    override fun onStop() {
        BackgroundDownloads.activityStopping(isChangingConfigurations)
        TidePreviewDownloads.get(applicationContext).activityStopped(isChangingConfigurations)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("stationDialogSession", dialogSession)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dialogSession = savedInstanceState?.getInt("stationDialogSession") ?: 0
        handleDestination(intent, restoring = savedInstanceState != null, created = true)
        val chartPacks by lazy { io.openwaters.slackwater.android.map.ChartPackManager.get(applicationContext) }
        if (automaticChartDownloads) lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                io.openwaters.slackwater.android.map.chartCoverage(applicationContext).collect { coverage ->
                    chartPacks.setDesired(coverage.specs, coverage.pendingFix, coverage.incompleteStations)
                }
            }
        }
        if (automaticChartDownloads) lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                val downloads = OnlineGateDownloads.get(applicationContext)
                val fits = TidePreviewDownloads.get(applicationContext)
                val selected = automaticFitCandidates(applicationContext)
                launch { fits.fitWhileStarted(selected) }
                // Only a visible app may start the background job, so this watches while started.
                launch { BackgroundDownloads.whileVisible(applicationContext) }
                downloads.prefetchWhileStarted(automaticOnlineCandidates(applicationContext, selected))
            }
        }
        enableWaterEdgeToEdge()
        setContent {
            var showDownloads by key(dialogSession) {
                androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
            }
            CompositionLocalProvider(LocalDialogSession provides dialogSession, io.openwaters.slackwater.android.detail.LocalOpenDownloads provides { showDownloads = true }) {
            SlackwaterTheme {
                LaunchedEffect(Unit) { withContext(Dispatchers.IO) { ShortcutPublisher.publish(this@MainActivity) } }
                if (showDownloads) io.openwaters.slackwater.android.map.ChartDownloads(chartPacks) { showDownloads = false }
                if (badLink) {
                    AlertDialog(onDismissRequest = { badLink = false }, text = { Text(stringResource(R.string.detail_invalid_link)) },
                        confirmButton = { TextButton(onClick = { badLink = false }) { Text(stringResource(R.string.close)) } })
                }
                var focusMap by remember { mutableStateOf<io.openwaters.slackwater.android.core.station.StationIdentity?>(null) }
                Surface(Modifier.fillMaxSize()) {
                    // The list stays composed under an alert's destination, so its scroll, search and page survive.
                    Box(if (destination == null) Modifier.fillMaxSize() else Modifier.fillMaxSize().clearAndSetSemantics {}) {
                        StationsHome(onDownloads = { showDownloads = true }, coveredByAlert = destination != null, externalMapFocus = focusMap,
                            consumeFocus = { focusMap = null },
                            linkPending = linkPending, linkOpened = linkOpened)
                    }
                    destination?.let { target ->
                        key(target, dialogSession) {
                            val back = {
                                setIntent(Intent(this@MainActivity, MainActivity::class.java))
                                dialogSession++
                                destination = null
                            }
                            androidx.activity.compose.BackHandler(onBack = back)
                            CompositionLocalProvider(io.openwaters.slackwater.android.map.LocalOpenStationMap provides { station ->
                                back()
                                focusMap = station
                            }) {
                            StationPage(remember { StationListModel.get(this@MainActivity) }, target.station,
                                remember { Instant.now() }, target.event, onBack = back)
                            }
                        }
                    }
                }
            }
            }
        }
    }
}
