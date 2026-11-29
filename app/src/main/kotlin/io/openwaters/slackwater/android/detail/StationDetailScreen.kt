package io.openwaters.slackwater.android.detail

import io.openwaters.slackwater.android.stations.kind
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalConfiguration
import io.openwaters.almanac.MoonIllumination
import io.openwaters.slackwater.android.SlackwaterTheme
import io.openwaters.slackwater.android.StationDialogContent
import io.openwaters.slackwater.android.rememberStationDialog
import android.animation.ValueAnimator
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.ExtremeKind
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.alerts.*
import io.openwaters.slackwater.android.calendars.StationCalendarButton
import io.openwaters.slackwater.android.core.planning.AlertTrigger
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.core.timeline.*
import io.openwaters.slackwater.android.data.*
import io.openwaters.slackwater.android.stations.StationListModel
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private val PagePadding = 16.dp

private data class LoadedDetail(val timeline: DetailTimeline, val ready: PredictionResult.Ready)

@Composable
internal fun StationDetailScreen(model: StationListModel, id: StationId, clock: Instant, linkedTime: Instant?,
                                onOpen: (StationId) -> Unit, onBack: () -> Unit, recordVisit: Boolean = true,
                                downloads: OnlineGateDownloads = OnlineGateDownloads.get(LocalContext.current)) {
    SlackwaterTheme { StationDetailBody(model, id, clock, linkedTime, onOpen, onBack, recordVisit, downloads) }
}

@Composable
private fun StationDetailBody(model: StationListModel, id: StationId, clock: Instant, linkedTime: Instant?,
                                onOpen: (StationId) -> Unit, onBack: () -> Unit, recordVisit: Boolean, downloads: OnlineGateDownloads) {
    val context = LocalContext.current.applicationContext
    val repository = remember { AndroidPredictionRepository(context) }
    val catalog = remember { BundledStationCatalog(context.assets) }
    val online by downloads.online.collectAsState()
    val records = remember { DetailRecords(context.assets) }
    val identity by produceState<StationResolution?>(null, id) { value = catalog.resolve(id) }
    val resolved = identity
    val known = (resolved as? StationResolution.Successor)?.target ?: resolved as? StationResolution.Known
    val station = known?.identity
    val live = known is StationResolution.Live
    DisposableEffect(station?.id, live, recordVisit) {
        val queue = TidePreviewDownloads.get(context)
        val opened = station?.id?.takeIf { live && recordVisit }
        if (opened != null) queue.openStation.value = opened
        onDispose { if (opened != null) queue.openStation.compareAndSet(opened, null) }
    }
    val data by model.state.collectAsState()
    val prefs by model.readingPreferences.collectAsState()
    val revision by ModelStore.get(context).revision.collectAsState()
    val metadata by produceState<DetailMetadata?>(null, station) {
        value = station?.let { withContext(Dispatchers.IO) { records.metadata(it) } }
    }
    LaunchedEffect(station?.id, live, recordVisit) { if (recordVisit && live && station != null) model.launchEdit { model.places.recordVisit(station.id) } }
    val zone = station?.plotZone() ?: ZoneOffset.UTC
    var restoredTime by rememberSaveable { mutableStateOf(linkedTime?.toString()) }
    var restoredDay by rememberSaveable { mutableStateOf<String?>(null) }
    var pickerRevision by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf<LoadedDetail?>(null) }
    var loading by remember { mutableStateOf(true) }
    var reloadAt by remember { mutableStateOf<Instant?>(null) }
    val expired = loaded?.timeline?.takeIf {
        it.mode == TimelineMode.PREVIEW && it.state.now !in it.state.coverage.start..it.state.coverage.end
    }
    LaunchedEffect(expired) {
        if (expired != null) {
            loading = true
            reloadAt = expired.state.now
            restoredTime = null
            restoredDay = null
            loaded = null
            expired.close()
        }
    }
    DisposableEffect(Unit) { onDispose { loaded?.timeline?.close() } }
    LaunchedEffect(station, revision, reloadAt, pickerRevision) {
        if (station == null || !live) { loading = resolved == null; return@LaunchedEffect }
        val previous = loaded?.timeline
        if (previous?.mode == TimelineMode.ONLINE && (previous.missingDay != null || previous.state.onlineDayRequested != null)) {
            return@LaunchedEffect
        }
        val anchor = restoredDay?.let(LocalDate::parse)
        val instant = previous?.state?.selected ?: restoredTime?.let(Instant::parse) ?: clock.takeIf { restoredDay != null }
        val now = previous?.state?.now ?: reloadAt ?: clock
        val day = anchor ?: (instant ?: now).atZone(zone).toLocalDate()
        val window = TimelineWindow.fixed(day, zone)
        var next: DetailTimeline? = null
        try {
            loading = previous == null && (loading || metadata?.gate?.online != true)
            var result = repository.load(station.id, TimeSpan(window.start, window.end), PredictionPurpose.DISPLAY)
            if (result is PredictionResult.Unavailable && instant != null && station.kind == StationKind.CanadianTide) {
                result = repository.load(station.id, TimeSpan(now, now), PredictionPurpose.DISPLAY)
            }
            val ready = result.onlineTimelineBlock(window) ?: result as? PredictionResult.Ready
            if (ready != null) next = openDetailTimeline(repository, station, zone, now, ready,
                !ValueAnimator.areAnimatorsEnabled(), instant, day.takeIf { ready.capabilities == StationCapabilities.ONLINE_CURRENT } ?: anchor)
            if (previous != null && next != null) {
                do {
                    val settled = snapshotFlow { previous.state }.first { !it.busy }
                    next.restorePosition(settled)
                    val current = previous.state
                } while (current.busy || settled.selected != current.selected || settled.anchor != current.anchor)
            }
            previous?.close()
            loaded = if (next != null && ready != null) LoadedDetail(next, ready) else null
            next = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.w("StationDetail", "Cannot load ${id.value}", error)
            previous?.close()
            loaded = null
        } finally { next?.close(); loading = false }
    }
    val detail = loaded.takeIf { expired == null }
    val timeline = detail?.timeline
    DetailHinge(timeline)
    if (timeline != null && station != null) {
        DetailTimelineEffects(timeline, station, prefs.effectiveThresholdKn(station.id), prefs.showSky, online) { day ->
            downloads.fetch(station.id, day)
        }
        LaunchedEffect(timeline) {
            snapshotFlow { timeline.state }.collect { state ->
                if (state.viewport > 0.0 && state.motion != TimelineMotion.INITIAL_POSITIONING) {
                    val position = state.move?.to?.takeIf { state.motion == TimelineMotion.HINGE_FOLLOW } ?: state.selected
                    restoredTime = if (io.openwaters.slackwater.android.core.timeline.isNearSessionNow(position, state.now)) null else position.toString()
                    restoredDay = state.anchor.toString()
                }
            }
        }
    }
    val gate = metadata?.gate?.online == true
    val today = (timeline?.state?.now ?: clock).atZone(zone).toLocalDate()
    val requestedDay = timeline?.missingDay ?: restoredDay?.let(LocalDate::parse)
        ?: (restoredTime?.let(Instant::parse) ?: clock).atZone(zone).toLocalDate()
    val gateId = station?.id?.takeIf { gate }
    val missing = gate && !loading && (detail == null || timeline?.missingDay != null)
    var retry by remember(id, requestedDay) { mutableIntStateOf(0) }
    LaunchedEffect(gateId, today, online, detail != null) {
        if (gateId != null && online && detail != null) downloads.refreshIfStale(gateId, today)
    }
    LaunchedEffect(gateId, missing, requestedDay, retry, online) {
        if (gateId != null && missing && online) {
            val covered = downloads.fetch(gateId, requestedDay, manual = retry > 0)
            if (covered && timeline?.missingDay == requestedDay) timeline.dispatch(TimelineAction.PickDay(requestedDay))
            if (requestedDay != today) downloads.refreshIfStale(gateId, today)
        }
    }
    var picker by rememberStationDialog<String?>(null)
    fun pickDay(day: LocalDate) {
        if (timeline != null) timeline.dispatch(TimelineAction.PickDay(day))
        else {
            restoredDay = day.toString()
            restoredTime = day.atTime(12, 0).atZone(zone).toInstant().toString()
            pickerRevision++
        }
        picker = null
    }
    val scroll = rememberScrollState()
    val page = rememberDetailPageScroll(scroll)
    val tour by model.tour.state.collectAsState()
    val moon = if (live && !missing && timeline != null) rememberDetailMoon(timeline.state.selected) else null
    val anchors = remember(id) { TourAnchors() }
    Surface(Modifier.fillMaxSize()) { CompositionLocalProvider(LocalTourAnchors provides anchors) { Box(Modifier.fillMaxSize()) {
        // The page scrolls under the status bar, so the sky can start at the very top of the screen (scrubber §1).
        val statusBar = WindowInsets.safeDrawing.only(WindowInsetsSides.Top)
        val statusBarHeight = statusBar.getTop(LocalDensity.current)
        val pageTop = with(LocalDensity.current) { statusBarHeight.toDp() } + PagePadding
        // The side safe areas pad inside the scroll container, not outside it: a vertical scroll clips its content
        // to its own width plus 30 dp, which would cut the strip off short of a camera cutout in landscape.
        Column(Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
            .then(page.viewportModifier).onGloballyPositioned { page.measureViewport(it, scroll, statusBarHeight) }
            .verticalScroll(scroll).windowInsetsPadding(statusBar)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).padding(PagePadding),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val selected = timeline?.state?.let { if (it.home) null else it.selected }
            val link = detailShareLink(metadata?.route, timeline?.state?.selected.takeUnless { missing }, timeline?.state?.now ?: clock, zone)
            val charted = resolved != null && live && station != null && !missing && detail != null
            DetailHeader(station, id, live, data, link, linkedTime != null, onSky = charted, onBack) {
                if (station != null) model.launchEdit { model.places.setFavorite(station.id, data?.favorites?.contains(station.id) != true) }
            }
            if (linkedTime != null && timeline == null && station != null) Text(station.timeLabel(linkedTime))
            when {
                resolved == null || (live && loading && detail == null) -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                !live || station == null -> {
                    Text(stringResource(R.string.detail_unavailable), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.detail_gap))
                    if (station != null) DetailFeedback(station, selected ?: clock, link, unavailable = true)
                }
                missing -> {
                    LegacyAxisNow(repository, station.id, revision, clock, prefs.speedUnit)
                    val saved = onlineCoverage(station.id, revision)
                    if (saved.isNotEmpty()) ScheduleWeekBar(requestedDay, requestedDay.plusDays(6), clock, zone,
                        choose = { picker = requestedDay.toString() }, change = { pickDay(requestedDay.plusWeeks(it.toLong())) })
                    OnlineGateStatus(downloads, station.id, requestedDay, today, zone, revision, online,
                        explanation = { GateExplanation(metadata?.gate, prefs.speedUnit) }, retry = { retry++ }) {
                        val now = Instant.now()
                        if (timeline != null) timeline.dispatch(TimelineAction.Now(now))
                        else {
                            restoredDay = now.atZone(zone).toLocalDate().toString()
                            restoredTime = now.toString()
                            reloadAt = now
                        }
                    }
                    OnlineAlternative(station, model, repository, clock, revision, onOpen)
                    // Detail §12.3 at the pinned product documents (96567d88): the card is followed by "the footer
                    // disclaimer and report menu without a provenance note. Reports use the time sent because there
                    // is no selected moment." The earlier documents replaced the footer and listed that as an iOS bug.
                    // A saved gate on an uncovered week still has the time the user chose, and reports carry that.
                    Text(stringResource(R.string.detail_notice), style = MaterialTheme.typography.bodySmall)
                    DetailFeedback(station, timeline?.state?.selected, link)
                }
                detail == null -> MissingPredictions(station, metadata, model)
                else -> DetailContent(station, detail, prefs, repository, downloads, revision, metadata, moon, pageTop, page.scheduleModifier(scroll),
                    related = { DetailRelated(station, metadata, model, onOpen, nearby = false) }) {
                    page.cancelRestore()
                    picker = it.toString()
                }
            }
            if (station != null) {
                if (live) {
                    if (station.series == StationSeries.Current && station.kind != StationKind.DerivedGate) {
                        io.openwaters.slackwater.android.map.ComfortCurrentControl(prefs, station.id, model.readingStore)
                    }
                    if (!missing && (station.kind != StationKind.CanadianCurrent || metadata != null) && (!gate || detail != null)) {
                        StationCalendarButton(station.id)
                        Text(stringResource(R.string.detail_notice), style = MaterialTheme.typography.bodySmall)
                        DetailProvenance(station, metadata, detail?.ready,
                            metadata?.reference?.let { data?.stations?.get(StationId(it))?.name })
                        DetailFeedback(station, timeline?.state?.selected ?: clock, link)
                    }
                    StationDetails(station, metadata, detail?.ready, prefs.speedUnit, today, zone, revision)
                }
                if (!live) DetailProvenance(station, metadata, null, null)
                DetailRelated(station, metadata, model, onOpen, nearby = true)
            }
        }
        DetailTour(model.tour, tour, id, station?.name.orEmpty(), timeline, anchors, scroll, prefs.showSky,
            moonCardAvailable = if (timeline == null && (loading || expired != null)) null else moon != null, preferences = model.readingStore, beforeScroll = page::cancelRestore)
    } } }
    picker?.let { day ->
        StationDialogContent { DetailDatePicker(LocalDate.parse(day), ::pickDay, { picker = null }) }
    }
}

@Composable
private fun DetailContent(station: StationIdentity, detail: LoadedDetail, prefs: ReadingPreferences,
                          repository: PredictionRepository, downloads: OnlineGateDownloads, revision: Long, metadata: DetailMetadata?, moon: MoonIllumination?, pageTop: androidx.compose.ui.unit.Dp, scheduleModifier: Modifier, related: @Composable () -> Unit, pick: (LocalDate) -> Unit) {
    val timeline = detail.timeline
    val state = timeline.state
    val series = timeline.series
    val cap = detail.ready.capabilities
    val threshold = prefs.effectiveThresholdKn(station.id)
    val supportsAlerts = cap.supports(PredictionPurpose.ALERT)
    val units = prefs.heightUnits()
    DetailAlertControls { rules, edit, showRules ->
        val base = remember(series, cap, state.now, threshold) {
            val next = when (series) {
                is PredictionSeries.Tide -> series.events.firstOrNull { it.time >= state.now }?.let { AlertTrigger.TideExtreme(it.kind == ExtremeKind.HIGH) to it.time }
                is PredictionSeries.Current -> series.events.firstOrNull { it.time >= state.now &&
                    it.kind != CurrentEventKind.MIN_FLOOD && it.kind != CurrentEventKind.MIN_EBB }?.let {
                    (if (it.kind == CurrentEventKind.SLACK) AlertTrigger.SlackWindowOpens else AlertTrigger.CurrentPeak(it.kind == CurrentEventKind.MAX_FLOOD)) to it.time }
                is PredictionSeries.Derived -> series.slacks.firstOrNull { it.time >= state.now }?.let { AlertTrigger.Slack to it.time }
            }
            val occurrence = if (next?.first == AlertTrigger.SlackWindowOpens && series is PredictionSeries.Current) {
                io.openwaters.slackwater.slackRuns(series.points, series.events, threshold)
                    .firstOrNull { next.second >= it.start && next.second <= it.end }?.start ?: next.second
            } else next?.second
            ChartAlertSelection(station, cap, next?.first ?: when (series) {
                is PredictionSeries.Tide -> AlertTrigger.TideExtreme(true)
                is PredictionSeries.Current -> AlertTrigger.SlackWindowOpens
                is PredictionSeries.Derived -> AlertTrigger.Slack
            }, next?.second ?: state.now, occurrence)
        }
        val markerSpan = TimeSpan(state.coverage.start, state.coverage.end)
        val marks = rememberAlertMarkers(true, base, rules, markerSpan, threshold, repository)
        var parked by remember(timeline) { mutableStateOf<Instant?>(null) }
        val press: ((Instant) -> Unit)? = if (supportsAlerts) ({ at -> parked = at }) else null
        val directAlert: ((Instant) -> Unit)? = if (supportsAlerts) ({ at ->
            plotSelection(series, base, at, units)?.lineDraft(true, rules, state.now)?.let(edit)
        }) else null
        val input: (String) -> Modifier = { spoken -> Modifier.detailTimelineInput(timeline, spoken, press, directAlert,
            if (timeline.mode == TimelineMode.PREVIEW) null else pick) }
        // The page insets its content from the side safe areas; the strip and sky paint on under them while their time
        // axis, centre line and controls stay on the content, as the iOS strip stretches rather than widens.
        val sideInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal).asPaddingValues()
        val direction = LocalLayoutDirection.current
        TimelineCanvas(station, series, timeline.days, state.selected, state.now, inputModifier = input,
            thresholdKnots = threshold, alertMoments = marks, useFeet = units == HeightUnits.IMPERIAL,
            speedUnit = SpeedUnitKind.valueOf(prefs.speedUnit.name), bearingDegrees = prefs.setFormat == SetFormat.DEGREES,
            approximate = cap == StationCapabilities.BOUNDED_CURRENT || cap == StationCapabilities.PROVISIONAL_CURRENT,
            chartModel = detail.ready.chartModel, modelYear = state.now.atZone(timeline.zone).year,
            showSky = prefs.showSky, fixedWindow = timeline.mode != TimelineMode.CONTINUOUS,
            parked = parked?.epochSecond?.div(60) == state.selected.epochSecond / 60, bleed = PagePadding, paintStart = sideInsets.calculateStartPadding(direction),
            paintEnd = sideInsets.calculateEndPadding(direction), pageTop = pageTop, controlsVisible = state.pillsVisible, onTarget = timeline::jump, onNow = { timeline.dispatch(TimelineAction.Now(Instant.now())) })
        val active = state.selected.takeIf { state.motion == TimelineMotion.RESTING && (!state.home || parked?.epochSecond?.div(60) == it.epochSecond / 60) }
        if (supportsAlerts) AlertLine(active?.let { plotSelection(series, base, it, units) } ?: base, active != null, rules, state.now, edit)
        detail.ready.slackErrorBoundMinutes?.let { Text(stringResource(R.string.detail_bound, station.name, it)) }
        if (cap == StationCapabilities.TIDE_PREVIEW || cap == StationCapabilities.PROVISIONAL_CURRENT) {
            Text(stringResource(R.string.detail_more_data))
            if (cap == StationCapabilities.TIDE_PREVIEW) {
                Text(stringResource(R.string.tide_download_saved))
                Text(stringResource(R.string.detail_preview,
                    DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(timeline.zone).format(state.coverage.end)))
            }
        }
        if (station.kind == StationKind.CanadianTide || cap == StationCapabilities.PROVISIONAL_CURRENT) {
            TideDownloadControls(station.id, StationListModel.get(LocalContext.current))
        }
        if (timeline.mode == TimelineMode.ONLINE) {
            val today = state.now.atZone(timeline.zone).toLocalDate()
            OnlineGateValidity(downloads, station.id, today, timeline.zone, revision)
            state.onlineDayRequested?.let { day ->
                val online by downloads.online.collectAsState()
                val scope = rememberCoroutineScope()
                OnlineGateStatus(downloads, station.id, day, today, timeline.zone, revision, online, retry = {
                    val generation = timeline.state.generation
                    scope.launch {
                        if (downloads.fetch(station.id, day, manual = true) && timeline.state.generation == generation && timeline.state.onlineDayRequested == day) {
                            timeline.online(day, generation)
                        }
                    }
                }) { timeline.dispatch(TimelineAction.Now(Instant.now())) }
            }
        }
        DetailSummary(station, timeline, prefs, repository, moon, metadata?.pairedTide?.let { StationListModel.get(LocalContext.current).catalog.collectAsState().value?.byId?.get(it)?.name },
            cap == StationCapabilities.PROVISIONAL_CURRENT || cap == StationCapabilities.BOUNDED_CURRENT)
        metadata?.magnitudeNote?.let { Text(stringResource(R.string.detail_context, it)) }
        related()
        Box(scheduleModifier.fillMaxWidth()) {
            DetailSchedule(station, timeline, prefs, repository, revision) { pick(state.anchor) }
        }
        TextButton(onClick = showRules) { Text(stringResource(R.string.reminder_my_alerts)) }
    }
}

@Composable
private fun MissingPredictions(station: StationIdentity, metadata: DetailMetadata?, model: StationListModel) {
    Text(stringResource(R.string.detail_no_data))
    metadata?.magnitudeNote?.let { Text(stringResource(R.string.detail_context, it)) }
    if (station.kind == StationKind.CanadianTide || (station.kind == StationKind.CanadianCurrent && metadata?.gate?.allowsFinalFit(station.id) == true)) {
        TideDownloadControls(station.id, model)
    } else if (metadata != null && station.kind == StationKind.DerivedGate) {
        val store = model.places.downloads
        val intent by store.state.collectAsState(null)
        val requestedId = metadata.pairedTide ?: return
        val queue = TidePreviewDownloads.get(LocalContext.current)
        val queued = intent?.getOrNull()?.requested?.contains(requestedId) == true
        Button(enabled = !queued, onClick = { model.launchEdit { queue.requestReference(requestedId) } }) {
            Text(stringResource(if (queued) R.string.detail_queued else R.string.detail_download))
        }
    }
}

@Composable
private fun OnlineAlternative(station: StationIdentity, model: StationListModel, repository: PredictionRepository,
                              now: Instant, revision: Long, open: (StationId) -> Unit) {
    val catalog by model.catalog.collectAsState()
    val alternative by produceState<StationIdentity?>(null, station.id, catalog, revision) {
        value = withContext(Dispatchers.Default) {
            val span = TimeSpan(now, now.plusSeconds(600))
            val candidates = rankByDistance(catalog?.byId?.values.orEmpty().filter {
                it.id != station.id && (it.kind == StationKind.Current || it.kind == StationKind.CanadianCurrent)
            }, station.coordinate).sortedBy { it.identity.kind != StationKind.CanadianCurrent }
            candidates.firstOrNull {
                val result = repository.load(it.id, span, PredictionPurpose.DISPLAY) as? PredictionResult.Ready
                result?.capabilities?.continuous == true
            }?.identity
        }
    }
    alternative?.let { TextButton(onClick = { open(it.id) }) { Text(stringResource(R.string.detail_instead, it.name)) } }
}

/**
 * CHS data model §4 and detail §11: an online gate whose download predates kept vectors shows that download's speed now
 * as an approximate axis speed, with no slack or window, until a full-vector download covers today.
 */
@Composable
private fun LegacyAxisNow(repository: PredictionRepository, id: StationId, revision: Long, now: Instant, unit: SpeedUnit) {
    // "Now" follows the wall clock from the page's time, which a page opened from a link keeps fixed, each minute and
    // after the phone sleeps, and clears once no axis-only sample covers it.
    // Kept apart from the reads, which restart on every write, so a write doesn't pull "Now" back to the page's time.
    val opened = remember(now) { Instant.now() }
    val speed by produceState<Double?>(null, repository, id, revision, now) {
        while (true) {
            value = repository.approximateAxisSpeed(id, now.plus(Duration.between(opened, Instant.now())))
            delay(60_000)
        }
    }
    val knots = speed ?: return
    val locale = LocalConfiguration.current.locales[0]
    val value = formatSpeedValue(kotlin.math.abs(knots), unit.kind, locale)
    val label = stringResource(R.string.card_approximate_axis)
    val printed = stringResource(R.string.card_value_unit, value, stringResource(when (unit) {
        SpeedUnit.KNOTS -> R.string.unit_knots
        SpeedUnit.KILOMETRES_PER_HOUR -> R.string.unit_kilometres_per_hour
        SpeedUnit.METRES_PER_SECOND -> R.string.unit_metres_per_second
    }))
    val spoken = stringResource(R.string.chart_now) + ", $label " + stringResource(R.string.card_value_unit, value, stringResource(when (unit) {
        SpeedUnit.KNOTS -> R.string.spoken_knots
        SpeedUnit.KILOMETRES_PER_HOUR -> R.string.spoken_kilometres_per_hour
        SpeedUnit.METRES_PER_SECOND -> R.string.spoken_metres_per_second
    }))
    Column(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = spoken },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(R.string.chart_now), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(printed, style = MaterialTheme.typography.titleLarge)
    }
}
