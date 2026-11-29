package io.openwaters.slackwater.android.stations

import io.openwaters.slackwater.android.StationDialogContent
import io.openwaters.slackwater.android.rememberStationDialog
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.station.LocationSlot
import io.openwaters.slackwater.android.core.station.RankedStation
import io.openwaters.slackwater.android.core.station.RankingAnchor
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationSeries
import io.openwaters.slackwater.android.core.station.formatCoordinate
import io.openwaters.slackwater.android.core.station.formatNauticalMiles
import androidx.compose.ui.platform.LocalConfiguration
import io.openwaters.slackwater.android.core.station.promptRefused
import io.openwaters.slackwater.android.data.ReadingPreferences
import java.time.Instant
import kotlinx.coroutines.delay

private val GoGreen = Color(0xFF88B868)
private val AttentionAmber = Color(0xFFE8A33D)
private val SunTint = Color(0xFFF0C860)

private val locationPermissions = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

/** The home surface: My Location, Favorites, Near Me and Recents, each station once (list §§3–5). */
@Composable
fun StationListScreen(
    model: StationListModel,
    onOpen: (StationId) -> Unit,
    onSearch: () -> Unit,
    onDownloads: () -> Unit,
    now: Instant,
    showing: Boolean = true,
    onMap: (() -> Unit)? = null,
    /** Raises the location prompt; a host that asks from above the list passes its own. */
    onAsk: (() -> Unit)? = null,
    searchButtonModifier: Modifier = Modifier,
    onSettings: () -> Unit = {},
    onSupport: () -> Unit = {},
) {
    val context = LocalContext.current
    val state by model.state.collectAsState()
    val readingPreferences by model.readingPreferences.collectAsState()
    val catalogFailed by model.catalogFailed.collectAsState()
    var chooser by rememberStationDialog<String?>(null)
    val listState = rememberLazyListState()
    val ask = onAsk ?: rememberLocationAsk(model, showing)

    val current = state
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(bottom = 88.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (current == null) {
                item {
                    Box(Modifier.fillMaxWidth().padding(32.dp), Alignment.Center) {
                        if (catalogFailed) Text(stringResource(R.string.list_catalog_unavailable)) else CircularProgressIndicator()
                    }
                }
            } else {
                locationSlot(current, model, readingPreferences, now, onOpen, onAsk = ask, onSettings = {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                })
                savedSection(R.string.list_favorites, current.sections.favorites, current, model, readingPreferences, now, onOpen,
                    onRemoved = { chooser = it.id.value }, isFavorites = true)
                nearMe(current, model, readingPreferences, now, onOpen) { series ->
                    model.launchEdit { model.listPreferences.setSeriesFilter(series) }
                }
                savedSection(R.string.list_recents, current.sections.recents, current, model, readingPreferences, now, onOpen,
                    onRemoved = { chooser = it.id.value }, isFavorites = false)
                listFooter(onDownloads, onSettings, onSupport)
            }
        }
        if (onMap != null) ExtendedFloatingActionButton(
            onClick = onMap, modifier = Modifier.align(Alignment.BottomEnd).safeDrawingPadding().padding(end = 16.dp, bottom = 24.dp).heightIn(min = 56.dp)
        ) { Text(stringResource(R.string.map_open)) }
        ExtendedFloatingActionButton(
            onClick = onSearch,
            modifier = searchButtonModifier.align(Alignment.BottomStart).safeDrawingPadding().padding(start = 16.dp, bottom = 24.dp).heightIn(min = 56.dp),
        ) { Text(stringResource(R.string.list_search)) }
    }

    val removedStation = chooser?.let { current?.removed?.get(StationId(it)) }
    LaunchedEffect(chooser, current != null, removedStation) {
        if (current != null && removedStation == null) chooser = null
    }
    removedStation?.let { removed ->
        StationDialogContent {
            ReplacementChooser(removed, model, readingPreferences, now, onDismiss = { chooser = null }) { replacement ->
                chooser = null
                model.launchEdit { model.places.replaceFavorite(removed.id, replacement) }
                onOpen(replacement)
            }
        }
    }
}

@Composable
private fun SectionHeading(text: String, modifier: Modifier = Modifier, color: Color = GoGreen) {
    // Uppercase is visual only: assistive technology hears the heading as written.
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelLarge,
        fontFamily = FontFamily.Monospace,
        color = color,
        modifier = modifier.semantics { heading(); contentDescription = text },
    )
}

/**
 * The My Location heading (list §4). With a fix, the position sits opposite the label on the same
 * row and the hero cards follow directly; the position has no card of its own. A position with no
 * room beside the label moves to the next line, at the leading edge.
 */
@Composable
internal fun LocationHeading(slot: LocationSlot) {
    if (slot == LocationSlot.Denied || slot == LocationSlot.NotDetermined) {
        SectionHeading(stringResource(R.string.list_my_location))
        return
    }
    val foreground = MaterialTheme.colorScheme.onSurface
    // A flow, not a row: a long translation or large text would otherwise squeeze the position into
    // a column of characters beside the label.
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(painterResource(R.drawable.ic_location_arrow), contentDescription = null, tint = foreground, modifier = Modifier.size(14.dp))
            SectionHeading(stringResource(R.string.list_my_location), color = foreground)
        }
        if (slot is LocationSlot.Located) Text(
            if (slot.approximate) stringResource(R.string.list_approximate_location) else formatCoordinate(slot.fix.coordinate),
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("location-position"),
        )
    }
}

private fun fallbackPlace(state: StationListState, firstRun: String) = state.lastOpenedName ?: firstRun

private fun LazyListScope.locationSlot(
    state: StationListState,
    model: StationListModel,
    preferences: ReadingPreferences,
    now: Instant,
    onOpen: (StationId) -> Unit,
    onAsk: () -> Unit,
    onSettings: () -> Unit,
) {
    item(key = "location-heading") { LocationHeading(state.slot) }
    if (state.slot !is LocationSlot.Located) item(key = "location-slot") {
        val firstRun = stringResource(R.string.list_first_run_region)
        val fallback = stringResource(R.string.list_showing_near, fallbackPlace(state, firstRun))
        when (state.slot) {
            is LocationSlot.Located -> Unit
            LocationSlot.Locating -> SlotTile(stringResource(R.string.list_finding_location), spinner = true)
            LocationSlot.Failed -> NoticeCard(stringResource(R.string.list_location_unavailable), fallback, null, null, AttentionAmber)
            LocationSlot.Denied -> NoticeCard(stringResource(R.string.list_location_unavailable), fallback,
                stringResource(R.string.list_go_to_settings), onSettings, AttentionAmber)
            LocationSlot.NotDetermined -> NoticeCard(stringResource(R.string.list_location_unavailable), fallback,
                stringResource(R.string.list_find_tides_near_me), onAsk, GoGreen)
        }
    }
    items(state.sections.heroes, key = { "hero-${it.id.value}" }) { hero ->
        StationCard(hero.identity, hero.distanceKm, now, preferences, { at, threshold -> model.card(hero.id, at, threshold) }, { onOpen(hero.id) })
    }
}

@Composable
private fun SlotTile(text: String, spinner: Boolean = false) {
    Surface(shape = RoundedCornerShape(24.dp), tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp)) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (spinner) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            Text(text, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
private fun NoticeCard(title: String, body: String, action: String?, onAction: (() -> Unit)?, accent: Color) {
    Surface(shape = RoundedCornerShape(24.dp), tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = accent)
            Text(body, style = MaterialTheme.typography.bodyMedium)
            if (action != null && onAction != null) {
                TextButton(onClick = onAction, modifier = Modifier.heightIn(min = 48.dp)) { Text(action, color = accent) }
            }
        }
    }
}

private fun LazyListScope.nearMe(
    state: StationListState,
    model: StationListModel,
    preferences: ReadingPreferences,
    now: Instant,
    onOpen: (StationId) -> Unit,
    onFilter: (StationSeries?) -> Unit,
) {
    item(key = "near-heading") {
        val heading = if (state.sections.anchor == RankingAnchor.FirstRun) stringResource(R.string.list_first_run_region)
        else stringResource(R.string.list_near_me)
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            SectionHeading(heading, Modifier.align(Alignment.CenterVertically).weight(1f))
            SeriesChips(state.filter, onFilter)
        }
    }
    items(state.sections.nearMe, key = { "near-${it.id.value}" }) { station ->
        val favorite = SwipeAction(stringResource(R.string.action_favorite), SunTint) {
            model.launchEdit { model.places.setFavorite(station.id, true) }
        }
        SwipeRow(leading = favorite, trailing = null) {
            StationCard(
                station.identity,
                station.distanceKm.takeIf { state.sections.showsDistances },
                now, preferences, { at, threshold -> model.card(station.id, at, threshold) }, { onOpen(station.id) },
                actions = listOf(CustomAccessibilityAction(favorite.label) { favorite.onAction(); true }),
            )
        }
    }
}

/** The three chips that narrow Near Me and search. Tapping the active one returns to All. */
@Composable
fun SeriesChips(filter: StationSeries?, onSelect: (StationSeries?) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((series, label, spoken) in listOf(
            Triple(null, R.string.list_filter_all, R.string.list_filter_show_all),
            Triple(StationSeries.Tide, R.string.list_filter_tides, R.string.list_filter_show_tides),
            Triple(StationSeries.Current, R.string.list_filter_currents, R.string.list_filter_show_currents),
        )) {
            val description = stringResource(spoken)
            FilterChip(
                selected = filter == series,
                onClick = { onSelect(if (series == filter) null else series) },
                label = { Text(stringResource(label)) },
                modifier = Modifier.heightIn(min = 48.dp).semantics { selected = filter == series; contentDescription = description },
            )
        }
    }
}

private fun LazyListScope.savedSection(
    heading: Int,
    ids: List<StationId>,
    state: StationListState,
    model: StationListModel,
    preferences: ReadingPreferences,
    now: Instant,
    onOpen: (StationId) -> Unit,
    onRemoved: (RemovedStation) -> Unit,
    isFavorites: Boolean,
) {
    if (ids.isEmpty()) return
    val prefix = if (isFavorites) "favorite" else "recent"
    item(key = "$prefix-heading") { SectionHeading(stringResource(heading)) }
    items(ids, key = { "$prefix-${it.value}" }) { id ->
        val removed = state.removed[id]
        val station = state.stations[id]
        when {
            removed != null && isFavorites -> {
                val remove = SwipeAction(stringResource(R.string.action_remove), AttentionAmber) {
                    model.launchEdit { model.places.forgetFavorite(id) }
                }
                SwipeRow(leading = null, trailing = remove) { RemovedStationCard(removed, remove) { onRemoved(removed) } }
            }
            station != null -> {
                val leading = if (isFavorites) null else SwipeAction(stringResource(R.string.action_favorite), SunTint) {
                    model.launchEdit { model.places.setFavorite(id, true) }
                }
                val trailing = if (isFavorites) {
                    SwipeAction(stringResource(R.string.action_unfavorite), AttentionAmber) {
                        // An unstarred station moves to the front of Recents rather than disappearing.
                        model.launchEdit { model.places.setFavorite(id, false) }
                    }
                } else {
                    SwipeAction(stringResource(R.string.action_remove), AttentionAmber) {
                        model.launchEdit { model.places.removeRecent(id) }
                    }
                }
                SwipeRow(leading = leading, trailing = trailing) {
                    StationCard(
                        station, null, now, preferences, { at, threshold -> model.card(id, at, threshold) }, { onOpen(id) },
                        actions = listOfNotNull(leading, trailing).map { action ->
                            CustomAccessibilityAction(action.label) { action.onAction(); true }
                        },
                    )
                }
                if (!isFavorites) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                        TextButton(onClick = trailing.onAction, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("${trailing.label} · ${station.name}")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RemovedStationCard(removed: RemovedStation, remove: SwipeAction, onChoose: () -> Unit) {
    val region = removed.lastKnown?.region?.ifEmpty { null }
    val headline = when {
        region == null -> stringResource(R.string.removed_gone_unknown)
        removed.withdrawnByChs -> stringResource(R.string.removed_withdrawn, region)
        else -> stringResource(R.string.removed_gone, region)
    }
    val detail = stringResource(if (removed.withdrawnByChs) R.string.removed_withdrawn_detail else R.string.removed_gone_detail)
    Surface(
        shape = RoundedCornerShape(24.dp),
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth().semantics {
            customActions = listOf(CustomAccessibilityAction(remove.label) { remove.onAction(); true })
        },
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(removed.lastKnown?.name ?: stringResource(R.string.removed_title), style = MaterialTheme.typography.titleMedium, color = AttentionAmber)
            Text(headline, style = MaterialTheme.typography.bodyMedium)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onChoose, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.removed_choose), color = AttentionAmber)
                }
                // Reachable by keyboard and switch access too, not only by swiping.
                TextButton(onClick = remove.onAction, modifier = Modifier.heightIn(min = 48.dp)) { Text(remove.label) }
            }
        }
    }
}

/**
 * The five stations nearest a removed favorite. Each card's caption gives its kind and provider and, when the removed
 * station's name is known, how far it is from there (list §6).
 */
@Composable
internal fun ReplacementChooser(
    removed: RemovedStation,
    model: StationListModel,
    preferences: ReadingPreferences,
    now: Instant,
    onDismiss: () -> Unit,
    onChoose: (StationId) -> Unit,
) {
    val state by model.state.collectAsState()
    val anchor = state?.sections?.anchor?.coordinate ?: io.openwaters.slackwater.android.core.station.FIRST_RUN_ANCHOR
    var choices by remember(removed) { mutableStateOf<List<RankedStation>>(emptyList()) }
    LaunchedEffect(removed) { choices = model.replacements(removed, anchor) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.removed_choose)) },
        text = {
            // Five cards with curves outgrow a phone's dialog.
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.removed_choose_prompt))
                val locale = LocalConfiguration.current.locales[0]
                // Without a last-known station the choices are ranked from the list's anchor, which has no name to give.
                val origin = removed.lastKnown?.name?.takeIf(String::isNotBlank)
                for (choice in choices) {
                    val distance = origin?.let {
                        stringResource(R.string.chooser_distance_from,
                            stringResource(R.string.list_distance_nm, formatNauticalMiles(choice.distanceKm, locale)), it)
                    }
                    StationCard(choice.identity, null, now, preferences, { at, threshold -> model.card(choice.id, at, threshold) }, { onChoose(choice.id) },
                        Modifier.testTag("replacement-${choice.id.value}"), caption = listOfNotNull(kindLabel(choice.identity), distance))
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}

/**
 * The system location prompt and its answer, read against the rationale flag around it. The prompt is raised once,
 * on a first launch, the first time [allowed] holds, and never again; it waits for the stored flag, so a slow read
 * never looks like a first launch. The returned function raises it on demand, as "Find tides near me" does.
 */
@Composable
fun rememberLocationAsk(model: StationListModel, allowed: Boolean): () -> Unit {
    val context = LocalContext.current
    val activity = context as? ComponentActivity
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var permissionResult by remember { mutableLongStateOf(0L) }
    LaunchedEffect(permissionResult, lifecycle) {
        if (permissionResult > 0) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { model.refreshLocation() }
    }
    val state by model.state.collectAsState()
    val listPreferences by model.preferences.collectAsState()
    var promptStarted by remember { mutableLongStateOf(0L) }
    var rationaleBefore by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val granted = grants.values.any { it }
        val rationaleAfter = activity?.let { a -> locationPermissions.any { ActivityCompat.shouldShowRequestPermissionRationale(a, it) } } ?: false
        model.location.promptAnswered(promptRefused(granted, rationaleBefore, rationaleAfter, SystemClock.elapsedRealtime() - promptStarted))
        permissionResult++
    }
    val ask = remember(launcher, activity) {
        {
            rationaleBefore = activity?.let { a -> locationPermissions.any { ActivityCompat.shouldShowRequestPermissionRationale(a, it) } } ?: false
            promptStarted = SystemClock.elapsedRealtime()
            model.locationPromptShown()
            launcher.launch(locationPermissions)
        }
    }
    val asked = listPreferences?.locationAsked
    LaunchedEffect(state != null, asked, allowed) {
        if (allowed && state != null && asked != null && model.claimLocationAsk(asked)) ask()
    }
    return ask
}
