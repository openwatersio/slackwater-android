package io.openwaters.slackwater.android.detail

import io.openwaters.slackwater.android.LocalDialogSession
import io.openwaters.slackwater.android.StationDialogContent
import io.openwaters.slackwater.android.rememberStationDialog
import io.openwaters.slackwater.android.core.tour.TourStep
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Resources
import android.text.format.DateFormat
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.openwaters.slackwater.android.alerts.plotZone
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.stations.*
import io.openwaters.slackwater.android.data.SpeedUnit
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun DetailHeader(station: StationIdentity?, id: StationId, live: Boolean, data: StationListState?,
                          link: String?, linked: Boolean, onSky: Boolean, back: () -> Unit, skyHeader: SkyHeader, toggle: () -> Unit) {
    val context = LocalContext.current
    val favorite = data?.favorites?.contains(station?.id ?: id) == true
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val backLabel = stringResource(if (linked) R.string.reminder_back_to_stations else R.string.station_back)
        IconButton(onClick = back, modifier = skyHeader.area("back").semantics { contentDescription = backLabel }) { Text("‹", style = MaterialTheme.typography.headlineMedium) }
        Spacer(Modifier.weight(1f))
        // Over the sky the label is white: the theme's green falls short of 4.5:1 on a day sky (scrubber §14).
        if (link != null) TextButton(modifier = skyHeader.area("share"), onClick = {
            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, link), null))
        }, colors = if (onSky) ButtonDefaults.textButtonColors(contentColor = androidx.compose.ui.graphics.Color.White)
            else ButtonDefaults.textButtonColors()) { Text(stringResource(R.string.detail_share)) }
        if (live) {
            val star = stringResource(if (favorite) R.string.station_unstar else R.string.station_star)
            IconButton(onClick = toggle, modifier = skyHeader.area("favorite").tourAnchor(TourStep.STAR).semantics { contentDescription = star }) {
                Text(if (favorite) "★" else "☆", color = if (favorite) androidx.compose.ui.graphics.Color(0xfff0c860) else MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.headlineSmall)
            }
        }
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        val map = io.openwaters.slackwater.android.map.LocalOpenStationMap.current
        Text(station?.name ?: id.value, skyHeader.area("name").then(if (map == null || station == null || station.kind == StationKind.Retired) Modifier else Modifier.clickable(onClickLabel = stringResource(R.string.detail_map), role = Role.Button) { map(station) }).semantics { heading() }, style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
        val location = (data?.slot as? LocationSlot.Located)?.fix?.coordinate
        val distance = if (location != null && station != null) stringResource(R.string.list_distance_nm,
            formatNauticalMiles(distanceKm(station.coordinate, location), LocalConfiguration.current.locales[0])) else null
        Text(listOfNotNull(station?.region?.takeIf(String::isNotBlank), distance).joinToString(" • "), skyHeader.area("region"))
    }
}

/** [now] is the page's clock: Nearby and chooser cards read at it and refresh when it moves, as the list's does. */
@Composable
internal fun DetailRelated(station: StationIdentity, meta: DetailMetadata?, model: StationListModel, open: (StationId) -> Unit,
                           nearby: Boolean, now: Instant) {
    val catalog by model.catalog.collectAsState()
    val listState = model.state.collectAsState().value
    val filter = listState?.filter
    val prefs by model.readingPreferences.collectAsState()
    val ranked by produceState(emptyList<RankedStation>(), station.id, catalog) {
        value = withContext(Dispatchers.Default) { rankByDistance(catalog?.byId?.values?.filter { it.id != station.id }.orEmpty(), station.coordinate) }
    }
    if (nearby) {
        Text(stringResource(R.string.detail_nearby), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(null to R.string.detail_all, StationSeries.Tide to R.string.detail_tides, StationSeries.Current to R.string.detail_currents).forEach { (series, label) ->
                FilterChip(selected = filter == series, onClick = { model.launchEdit { model.listPreferences.setSeriesFilter(series) } },
                    label = { Text(stringResource(label)) })
            }
        }
        val shown = ranked.filter { filter == null || it.identity.series == filter }.take(6)
        shown.forEach { row ->
            key(row.id) {
                // The distance is the caption's, so the card face gives none, as iOS's Nearby and the choosers do.
                val distance = stringResource(R.string.list_distance_nm, formatNauticalMiles(row.distanceKm, LocalConfiguration.current.locales[0]))
                StationCard(row.identity, null, now, prefs, { at, threshold -> model.card(row.id, at, threshold) }, { open(row.id) },
                    Modifier.testTag("nearby-station-${row.id.value}"),
                    caption = listOf(kindName(row.identity)),
                    // A station shown as 0.0 nm away has no bearing worth giving.
                    captionEnd = if (row.distanceKm < 0.05 * 1.852) distance
                        else stringResource(R.string.card_value_unit, distance, bearingText(station.coordinate, row.identity.coordinate)))
            }
        }
        if (shown.isNotEmpty()) NearbyMap(station, shown, now, prefs, open)
    } else {
        val paired = meta?.pairedTide?.let { catalog?.byId?.get(it) }
        val opposite = ranked.firstOrNull { it.distanceKm <= HERO_CROSS_SERIES_RADIUS_KM && it.identity.series != station.series }
        val other = paired ?: opposite?.identity
        if (other != null) TextButton(onClick = { open(other.id) }) {
            val name = stringResource(if (other.series == StationSeries.Current) R.string.detail_related_currents else R.string.detail_related_tides, other.name)
            Text(if (paired == null && opposite != null) name + " · " + stringResource(R.string.list_distance_nm,
                formatNauticalMiles(opposite.distanceKm, LocalConfiguration.current.locales[0])) else name)
        }
        val others = remember(station, ranked) { ranked.filter { station.place != null && it.identity.place == station.place } }
        var chooser by rememberStationDialog(false, station.id.value)
        if (others.isNotEmpty()) TextButton(onClick = { chooser = true }, Modifier.testTag("matching-stations")) {
            Text(stringResource(R.string.detail_namesakes, others.size))
        }
        if (chooser) StationDialogContent {
            // Every namesake, this station among them, nearest the list's anchor first, ordered once as the chooser opens
            // so a new fix never moves a row under a tap. Distances are only given from a fix: from the last-opened
            // place they would read as from the person (list §6).
            val sections = listState?.sections
            val anchor = remember(station, others) { sections?.anchor }
            val origin = anchor?.coordinate ?: FIRST_RUN_ANCHOR
            val matches = remember(station, others) { rankByDistance(others.map { it.identity } + station, origin) }
            StationChooser(station.name, matches, shown = station.id,
                distanceOrigin = if (anchor is RankingAnchor.Fix) stringResource(R.string.chooser_you) else null,
                model = model, preferences = prefs, now = now, onDismiss = { chooser = false }) { id ->
                model.launchEdit { model.places.chooseStation(id) }
                chooser = false
                if (id != station.id) open(id)
            }
        }
    }
}

@Composable
internal fun StationDetails(station: StationIdentity, meta: DetailMetadata?, ready: PredictionResult.Ready?,
                            speedUnit: SpeedUnit, today: LocalDate, zone: ZoneId, revision: Long,
                            onlineEnd: java.time.Instant? = null, provenance: (@Composable () -> Unit)? = null) {
    var expanded by rememberSaveable(station.id.value) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) { Text(stringResource(R.string.detail_details)) }
    if (!expanded) return
    val online = meta?.gate?.online == true
    val saved = if (online) onlineCoverage(station.id, revision) else emptyList()
    val method = when (ready?.capabilities) {
        StationCapabilities.DERIVED_TIMING -> R.string.detail_derived
        StationCapabilities.ONLINE_CURRENT, StationCapabilities.TIDE_PREVIEW -> R.string.detail_official
        StationCapabilities.SUBORDINATE_TIDE, StationCapabilities.SUBORDINATE_CURRENT -> R.string.detail_subordinate
        StationCapabilities.HARMONIC_CURRENT, StationCapabilities.HARMONIC_TIDE -> R.string.detail_harmonic
        null -> if (online && saved.isNotEmpty()) R.string.detail_official else null
        else -> R.string.detail_fitted
    }
    // Derived and online gates list no directions (detail §10.3); every other current gives both after its time zone.
    val series = (ready?.series as? PredictionSeries.Current)
        .takeIf { ready?.capabilities != StationCapabilities.ONLINE_CURRENT && ready?.capabilities != StationCapabilities.DERIVED_TIMING }
    fun bearing(degrees: Double?) = degrees?.let { "${Math.round(it).toInt()}°T" }
    listOf(R.string.detail_station to station.id.value, R.string.detail_position to formatCoordinate(station.coordinate),
        R.string.detail_zone to station.timezone, R.string.detail_flood_direction to bearing(series?.floodBearing),
        R.string.detail_ebb_direction to bearing(series?.ebbBearing),
        R.string.detail_datum to meta?.datum, R.string.detail_reference to meta?.reference,
        R.string.detail_source to meta?.credit, R.string.detail_license to station.license).forEach { (label, value) ->
        if (value != null) Text(stringResource(label) + " · " + value)
    }
    if (method != null) Text(stringResource(R.string.detail_prediction) + " · " + stringResource(method))
    provenance?.invoke()
    if (online) {
        GateExplanation(meta?.gate, speedUnit)
        if (saved.isEmpty()) Text(stringResource(R.string.card_not_downloaded), Modifier.testTag("online-detail-download-status"))
        else OnlineValidity(savedThrough(saved, today, zone, onlineEnd), today)
    }
    if (meta?.datum != null) Text(stringResource(R.string.detail_datum_note))
    if (station.kind == StationKind.DerivedGate) {
        if (meta?.highLag != null && meta.lowLag != null) Text(stringResource(R.string.detail_lag_value, meta.highLag, meta.lowLag))
        Text(stringResource(R.string.detail_shape_note))
    }
    meta?.meanFlow?.let { Text(stringResource(R.string.detail_flow) + " · " +
        if (kotlin.math.abs(it) < 0.05) stringResource(R.string.detail_none) else "%.2f kn".format(it)) }
}

/** "Predictions — not for navigation", centred across the page. */
@Composable
internal fun DetailNotice() {
    Text(stringResource(R.string.detail_notice), Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall,
        textAlign = TextAlign.Center)
}

/** [moment] is the selected time a report carries; with none, the report carries the time it is sent. */
@Composable
internal fun DetailFeedback(station: StationIdentity, moment: Instant?, link: String?, unavailable: Boolean = false) {
    var menu by remember(LocalDialogSession.current) { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val resources = LocalResources.current
    val mailer = LocalReportMailer.current
    fun report(kind: ReportKind) {
        menu = false
        val subject = resources.getString(kind.subject)
        val body = reportBody(resources, kind, station, moment, link, appVersionLabel(context), station.plotZone(),
            DateFormat.is24HourFormat(context))
        if (!mailer.open(context, reportMailUri(subject, body))) {
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(subject, reportClipboard(subject, body)))
            copied = true
        }
    }
    Box {
        if (unavailable) Column {
            Text(stringResource(R.string.detail_help))
            TextButton(onClick = { report(ReportKind.UNAVAILABLE) }) { Text(stringResource(R.string.detail_share_details)) }
        } else TextButton(onClick = { menu = true }) { Text(stringResource(R.string.detail_feedback)) }
        DropdownMenu(menu, { menu = false }) {
            ReportKind.menu.forEach { kind ->
                DropdownMenuItem(text = { Text(stringResource(kind.subject)) }, onClick = { report(kind) })
            }
        }
    }
    if (copied) AlertDialog(onDismissRequest = { copied = false }, title = { Text(stringResource(R.string.detail_mail_unavailable)) },
        text = { Text(stringResource(R.string.detail_copied)) }, confirmButton = {
            TextButton(onClick = { copied = false }) { Text(stringResource(R.string.close)) }
        })
}

/**
 * A current's footer sentence, picked by source the way the iOS current detail picks it (detail §10.1). Each sentence ends with
 * the flood direction, so with no bearing, or for a tide or gate, there is none.
 */
internal fun currentProvenance(resources: Resources, capabilities: StationCapabilities?, flood: Double?, speedUnit: SpeedUnit,
                               stationName: String, referenceName: String?): String? {
    val degrees = flood?.let { Math.round(it).toInt() } ?: return null
    return when (capabilities) {
        StationCapabilities.HARMONIC_CURRENT -> resources.getString(R.string.detail_noaa_current_footer, degrees,
            resources.getString(when (speedUnit) {
                // The unit's name on its own, not the form that follows a number (detail §10.1).
                SpeedUnit.KNOTS -> R.string.detail_footer_knots
                SpeedUnit.KILOMETRES_PER_HOUR -> R.string.pdf_kmh
                SpeedUnit.METRES_PER_SECOND -> R.string.pdf_ms
            }))
        // iOS leaves the reference out when it shares the station's name.
        StationCapabilities.SUBORDINATE_CURRENT -> resources.getString(R.string.detail_sub_current_footer,
            if (referenceName == null || referenceName == stationName) resources.getString(R.string.detail_sub_current_own)
            else resources.getString(R.string.detail_sub_current_reference, referenceName), degrees)
        StationCapabilities.FINAL_CURRENT, StationCapabilities.BOUNDED_CURRENT, StationCapabilities.PROVISIONAL_CURRENT ->
            resources.getString(R.string.detail_chs_current_footer, degrees)
        else -> null
    }
}

@Composable
internal fun DetailProvenance(station: StationIdentity, metadata: DetailMetadata?, ready: PredictionResult.Ready?, referenceName: String?,
                              speedUnit: SpeedUnit, credit: Boolean = true) {
    val flood = (ready?.series as? PredictionSeries.Current)?.floodBearing ?: metadata?.flood
    val basis = currentProvenance(LocalResources.current, ready?.capabilities, flood, speedUnit, station.name, referenceName) ?: when (ready?.capabilities) {
        StationCapabilities.HARMONIC_TIDE -> metadata?.publisher?.takeIf { !station.id.value.startsWith("noaa/") }?.let {
            stringResource(R.string.detail_publisher, it)
        } ?: if (station.id.value.startsWith("noaa/")) stringResource(R.string.detail_noaa_tide) else ready.source
        StationCapabilities.SUBORDINATE_TIDE -> stringResource(R.string.detail_noaa_sub, referenceName ?: metadata?.reference.orEmpty())
        StationCapabilities.HARMONIC_CURRENT, StationCapabilities.SUBORDINATE_CURRENT -> null
        StationCapabilities.TIDE_PREVIEW -> stringResource(R.string.detail_chs_preview)
        StationCapabilities.DERIVED_TIMING -> stringResource(R.string.detail_derived_source, station.name, referenceName ?: metadata?.reference.orEmpty())
        // Station details' Prediction row already reads this, and the sentence now sits beside it (#304).
        StationCapabilities.ONLINE_CURRENT -> null
        null -> null
        else -> stringResource(R.string.detail_chs_fit)
    }
    val line = listOfNotNull(metadata?.datum?.let { stringResource(R.string.detail_datum_source, it) }, basis).joinToString(" ")
    if (line.isNotBlank()) Text(line, style = MaterialTheme.typography.bodySmall)
    // Station details' Source row already gives the credit.
    if (credit) metadata?.credit?.takeIf { it.isNotBlank() && it != basis }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}
