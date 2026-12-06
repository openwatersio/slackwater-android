package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.data.ReadingPreferences
import io.openwaters.slackwater.android.map.NativeStationMap
import io.openwaters.slackwater.android.map.StationMapModel
import io.openwaters.slackwater.android.map.StationMapPin
import java.time.Instant
import kotlin.math.*

/**
 * Detail §11's map: the main map's basemap, pins and readings, framed on this station and the Nearby stations listed.
 * Pins carry their readings without names, since the list below names them. The map itself takes no gestures.
 * Each pin opens its station, and the rest of the map opens the full map here.
 */
@Composable
internal fun NearbyMap(station: StationIdentity, rows: List<RankedStation>, now: Instant, preferences: ReadingPreferences,
                       open: (StationId) -> Unit) {
    val context = LocalContext.current
    val map = io.openwaters.slackwater.android.map.LocalOpenStationMap.current
    val model = remember(context) { StationMapModel(context.applicationContext) }
    val revision by model.revision.collectAsState()
    val stations = remember(station, rows) { listOf(station) + rows.map { it.identity } }
    val frame = remember(stations) { stations.map { it.coordinate } }
    val pins by produceState(emptyList<StationMapPin>(), stations, now, preferences, revision) {
        value = model.pinsFor(stations, now, preferences)
    }
    var projected by remember(frame) { mutableStateOf(emptyList<Offset>()) }
    val label = stringResource(R.string.detail_map)
    val half = with(LocalDensity.current) { 24.dp.roundToPx() }
    Box(Modifier.fillMaxWidth().height(220.dp).clip(MaterialTheme.shapes.large).testTag("nearby-map")
        .then(if (map != null && station.kind != StationKind.Retired) Modifier.clickable(onClickLabel = label) { map(station) } else Modifier)) {
        NativeStationMap(
            pins = pins, selectedId = station.id, fix = null, cameraTarget = null, cameraZoom = 0.0,
            cameraRequest = 0, styleRequest = 0, onViewport = { _, _, _, _, _, _ -> }, onSelect = {},
            onBasemapStatus = {}, modifier = Modifier.matchParentSize(), fieldsEnabled = false, stationNames = false,
            frame = frame, onFrame = { projected = it },
        )
        // The pins are drawn by the map; these are their tap targets, in the list's order after this station's own.
        // Where pins stack, the nearer station's target is on top, and each station stays a card in the list.
        projected.drop(1).zip(rows).asReversed().forEach { (point, row) ->
            Box(Modifier.absoluteOffset { IntOffset(point.x.roundToInt() - half, point.y.roundToInt() - half) }
                .size(48.dp).testTag("nearby-pin-${row.id.value}")
                .clickable(onClickLabel = row.identity.name, role = Role.Button) { open(row.id) }
                .semantics { contentDescription = row.identity.name })
        }
    }
}

internal fun bearingText(origin: Coordinate, target: Coordinate): String {
    val lat = Math.toRadians(origin.latitude)
    val other = Math.toRadians(target.latitude)
    val delta = Math.toRadians(target.longitude - origin.longitude)
    val degrees = Math.toDegrees(atan2(sin(delta) * cos(other), cos(lat) * sin(other) - sin(lat) * cos(other) * cos(delta)))
    return formatSet((degrees + 360) % 360, false)
}
