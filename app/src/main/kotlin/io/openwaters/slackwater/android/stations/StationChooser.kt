package io.openwaters.slackwater.android.stations

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.WaterColors
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.data.ReadingPreferences
import io.openwaters.slackwater.android.map.BasemapStatus
import io.openwaters.slackwater.android.map.NativeStationMap
import java.time.Instant
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

@Composable
internal fun StationChooser(
    title: String,
    choices: List<RankedStation>,
    shown: StationId?,
    distanceOrigin: String?,
    replacing: Boolean = false,
    model: StationListModel,
    preferences: ReadingPreferences,
    now: Instant,
    onDismiss: () -> Unit,
    onChoose: (StationId) -> Unit,
) {
    val shownStation = choices.firstOrNull { it.id == shown }?.identity
    val explanation = when {
        replacing -> stringResource(R.string.removed_choose_prompt)
        shownStation == null -> stringResource(R.string.chooser_another)
        distanceOrigin != null && choices.firstOrNull()?.id == shown -> stringResource(R.string.chooser_closest)
        else -> stringResource(R.string.chooser_showing, chooserPlaceLabel(shownStation))
    }
    val shownNote = stringResource(R.string.chooser_shown)
    val locale = LocalConfiguration.current.locales[0]
    val captions = choices.associate { choice ->
        val distance = distanceOrigin?.let {
            stringResource(R.string.chooser_distance_from,
                stringResource(R.string.list_distance_nm, formatNauticalMiles(choice.distanceKm, locale)), it)
        }
        // The chooser keeps the provider: two gauges at one place differ only by it.
        choice.id to (listOfNotNull(kindLabel(choice.identity), shownNote.takeIf { choice.id == shown }) to distance)
    }
    var selectedId by rememberSaveable(shown?.value) { mutableStateOf(shown?.value) }
    val revealCard = remember(choices) { choices.associate { it.id to BringIntoViewRequester() } }
    val scope = rememberCoroutineScope()
    val fontScale = LocalDensity.current.fontScale
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = 520.dp).fillMaxWidth(.94f).fillMaxHeight(.92f), shape = MaterialTheme.shapes.extraLarge) {
            BoxWithConstraints(Modifier.padding(16.dp)) {
                val scrollHeader = maxHeight < (540 * fontScale).dp
                val mapHeight = (maxHeight * .30f).coerceIn(120.dp, 180.dp)
                val header: @Composable () -> Unit = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                        Text(explanation, style = MaterialTheme.typography.bodyMedium)
                        if (choices.isNotEmpty()) {
                            StationChooserMap(choices, captions, selectedId?.let(::StationId), Modifier.fillMaxWidth().height(mapHeight)) { id ->
                                selectedId = id.value
                                scope.launch { revealCard.getValue(id).bringIntoView() }
                            }
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!scrollHeader) header()
                    Column(Modifier.weight(1f).testTag("chooser-choices").verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (scrollHeader) header()
                        val tag = if (replacing) "replacement" else "chooser-station"
                        for (choice in choices) key(choice.id) {
                            val isSelected = selectedId == choice.id.value
                            StationCard(choice.identity, null, now, preferences,
                                { at, threshold -> model.card(choice.id, at, threshold) }, { onChoose(choice.id) },
                                Modifier.bringIntoViewRequester(revealCard.getValue(choice.id))
                                    .testTag("$tag-${choice.id.value}").semantics { selected = isSelected }
                                    .then(if (isSelected) Modifier.border(1.5.dp, WaterColors.primary, RoundedCornerShape(24.dp)) else Modifier),
                                caption = captions.getValue(choice.id).first, captionEnd = captions.getValue(choice.id).second)
                        }
                    }
                    TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.close)) }
                }
            }
        }
    }
}

@Composable
private fun StationChooserMap(
    choices: List<RankedStation>,
    captions: Map<StationId, Pair<List<String>, String?>>,
    selectedId: StationId?,
    modifier: Modifier,
    onSelect: (StationId) -> Unit,
) {
    val points = remember(choices) { choices.map { it.identity.coordinate } }
    var projected by remember(points) { mutableStateOf(emptyList<Offset>()) }
    var styleRequest by remember { mutableIntStateOf(0) }
    var basemapStatus by remember { mutableStateOf(BasemapStatus.Loading) }
    val halfTarget = with(LocalDensity.current) { 24.dp.roundToPx() }
    BoxWithConstraints(modifier.clip(MaterialTheme.shapes.large).testTag("chooser-map"), contentAlignment = AbsoluteAlignment.TopLeft) {
        val size = with(LocalDensity.current) { Size(maxWidth.toPx(), maxHeight.toPx()) }
        val centers = remember(projected, size, halfTarget) { separatePins(projected, size, halfTarget.toFloat()) }
        NativeStationMap(
            pins = emptyList(), selectedId = null, fix = null, cameraTarget = null, cameraZoom = 0.0,
            cameraRequest = 0, styleRequest = styleRequest, onViewport = { _, _, _, _, _, _ -> }, onSelect = {},
            onBasemapStatus = { basemapStatus = it },
            modifier = Modifier.matchParentSize(), fieldsEnabled = false, frame = points, onFrame = { projected = it },
        )
        Canvas(Modifier.matchParentSize()) {
            projected.zip(centers).forEach { (location, pin) ->
                if (location != pin) drawLine(WaterColors.onSurface, location, pin, 1.dp.toPx())
            }
        }
        choices.zip(centers).forEach { (choice, point) ->
            val isSelected = choice.id == selectedId
            val shape = if (choice.identity.series == StationSeries.Tide) RectangleShape else CircleShape
            val (lead, end) = captions.getValue(choice.id)
            val label = (listOf(chooserPlaceLabel(choice.identity)) + lead + listOfNotNull(end)).joinToString(", ")
            Box(
                Modifier.absoluteOffset { IntOffset(point.x.roundToInt() - halfTarget, point.y.roundToInt() - halfTarget) }
                    .zIndex(if (isSelected) 1f else 0f)
                    .size(48.dp)
                    .testTag("chooser-pin-${choice.id.value}")
                    .clickable(role = Role.Button) { onSelect(choice.id) }
                    .semantics {
                        contentDescription = label
                        selected = isSelected
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (isSelected) Box(Modifier.size(28.dp).border(2.5.dp, WaterColors.primary, CircleShape))
                Box(Modifier.size(12.dp).background(WaterColors.onSurface, shape).border(1.5.dp, WaterColors.surface, shape))
            }
        }
    }
    StationChooserBasemapStatus(basemapStatus, onRetry = { styleRequest++ })
}

@Composable
internal fun StationChooserBasemapStatus(basemapStatus: BasemapStatus, onRetry: () -> Unit) {
    val statusMessage = when (basemapStatus) {
        BasemapStatus.Slow -> R.string.map_slow
        BasemapStatus.Unavailable -> R.string.map_failure
        BasemapStatus.Retrying -> R.string.map_loading
        else -> null
    }
    if (statusMessage != null) FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(statusMessage), style = MaterialTheme.typography.bodySmall)
        if (basemapStatus != BasemapStatus.Retrying) {
            TextButton(onClick = onRetry) { Text(stringResource(R.string.map_retry)) }
        }
    }
}

private fun separatePins(points: List<Offset>, size: Size, halfTarget: Float): List<Offset> = buildList {
    val margin = minOf(halfTarget, size.minDimension / 2)
    val step = halfTarget * 4 / 3
    for (point in points) {
        fun fits(candidate: Offset) = none { abs(candidate.x - it.x) < step && abs(candidate.y - it.y) < step }
        if (fits(point)) {
            add(point)
            continue
        }
        // Spread overlapping touch targets around the station's actual location, which the leader line preserves.
        val nearby = (-4..4).flatMap { x -> (-4..4).map { y ->
            Offset((point.x + x * step).coerceIn(margin, size.width - margin),
                (point.y + y * step).coerceIn(margin, size.height - margin))
        } }
        add(nearby.filter(::fits).minByOrNull { (it - point).getDistanceSquared() } ?: point)
    }
}

private fun chooserPlaceLabel(station: StationIdentity): String =
    listOfNotNull(station.name, station.region.takeIf(String::isNotBlank)).joinToString(", ")
