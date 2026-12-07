package io.openwaters.slackwater.android.map

import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.openwaters.slackwater.android.WaterColors
import io.openwaters.slackwater.android.core.station.Coordinate
import io.openwaters.slackwater.android.core.station.StationId
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import kotlin.math.abs

// ChartPacks.swift at the parity pin uses the hosted Fiord style verbatim.
internal const val BASEMAP_STYLE_URL = "https://tiles.openfreemap.org/styles/fiord"

internal enum class BasemapStatus { Loading, Ready, Slow, Unavailable, Retrying, LocalOnly }

@Composable
internal fun NativeStationMap(
    pins: List<StationMapPin>,
    selectedId: StationId?,
    fix: Coordinate?,
    cameraTarget: Coordinate?,
    cameraZoom: Double,
    cameraRequest: Int,
    styleRequest: Int,
    onViewport: (south: Double, west: Double, north: Double, east: Double, zoom: Double, center: Coordinate) -> Unit,
    onSelect: (StationId?) -> Unit,
    onBasemapStatus: (BasemapStatus) -> Unit,
    modifier: Modifier = Modifier,
    bottomMarginDp: Int = 8,
    styleUrl: String = BASEMAP_STYLE_URL,
    localOnly: Boolean = false,
    retryTimeoutMillis: Long = 30_000L,
    fieldsEnabled: Boolean = true,
    stationNames: Boolean = true,
    fields: CurrentFieldFeatures? = null,
    showCurrentStations: Boolean = true,
    compassTopPx: Int = 0,
    frame: List<Coordinate>? = null,
    onFrame: (List<Offset>) -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val framed = frame != null
    val view = remember(context, lifecycle, framed) {
        MapLibre.getInstance(context)
        // MapLibre's default loading cover is light, and the app's system bar icons are always light.
        val options = MapLibreMapOptions.createFromAttributes(context).foregroundLoadColor(WaterColors.surface.toArgb())
        if (framed) options.textureMode(true).compassEnabled(false).rotateGesturesEnabled(false)
            .scrollGesturesEnabled(false).tiltGesturesEnabled(false).zoomGesturesEnabled(false)
            .doubleTapGesturesEnabled(false).quickZoomGesturesEnabled(false)
        val mapView = if (framed) object : MapView(context, options) {
            // Let the chooser scroll from the map's background while preserving attribution's own button.
            override fun onTouchEvent(event: MotionEvent): Boolean = false
            // MapView makes itself clickable, and so automatically focusable, and then focusable outright once the map
            // initialises; its attribution button is focusable too. A framed map takes no keyboard input, and out of touch
            // mode a focusable one takes the window's default focus, which scrolls its page down to it.
            init {
                focusable = NOT_FOCUSABLE
                descendantFocusability = FOCUS_BLOCK_DESCENDANTS
            }
            override fun setFocusable(focusable: Boolean) = super.setFocusable(false)
            override fun setFocusableInTouchMode(focusableInTouchMode: Boolean) = super.setFocusableInTouchMode(false)
        } else MapView(context, options)
        mapView.also {
            if (framed) it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            it.onCreate(null)
        }
    }
    var map by remember(view) { mutableStateOf<MapLibreMap?>(null) }
    var layers by remember(view) { mutableStateOf<StationLayers?>(null) }
    val viewport by rememberUpdatedState(onViewport)
    val select by rememberUpdatedState(onSelect)
    val reportStatus by rememberUpdatedState(onBasemapStatus)
    val reportFrame by rememberUpdatedState(onFrame)
    var mapSize by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val margin = with(density) { bottomMarginDp.dp.roundToPx() }
    val hitRadius = with(density) { 18.dp.toPx() }

    DisposableEffect(view, lifecycle) {
        var active = true
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> view.onStart()
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                Lifecycle.Event.ON_STOP -> view.onStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        view.getMapAsync { ready ->
            if (active) map = ready
        }
        onDispose {
            active = false
            lifecycle.removeObserver(observer)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onPause()
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) view.onStop()
            view.onDestroy()
        }
    }

    val ready = map
    if (ready != null) {
        DisposableEffect(ready, fieldsEnabled, showCurrentStations) {
            val idle = MapLibreMap.OnCameraIdleListener {
                val projection = ready.projection
                val bounds = projection.visibleRegion.latLngBounds
                val camera = ready.cameraPosition
                camera.target?.let { target ->
                    val fullWorld = abs(bounds.longitudeEast - bounds.longitudeWest) >= 359.99
                    viewport(bounds.latitudeSouth, if (fullWorld) -180.0 else wrap(bounds.longitudeWest),
                        bounds.latitudeNorth, if (fullWorld) 180.0 else wrap(bounds.longitudeEast),
                        camera.zoom, Coordinate(target.latitude, wrap(target.longitude)))
                }
            }
            val hitLayers = if (fieldsEnabled && showCurrentStations) stationHitLayers
                else stationHitLayers.filterNot { it == "station-vectors" }.toTypedArray()
            val tap = MapLibreMap.OnMapClickListener { at ->
                val xy = ready.projection.toScreenLocation(at)
                val hit = ready.queryRenderedFeatures(RectF(xy.x - hitRadius, xy.y - hitRadius,
                    xy.x + hitRadius, xy.y + hitRadius), *hitLayers)
                    .mapNotNull { feature ->
                        val point = feature.geometry() as? org.maplibre.geojson.Point ?: return@mapNotNull null
                        val screen = ready.projection.toScreenLocation(LatLng(point.latitude(), point.longitude()))
                        val dx = screen.x - xy.x
                        val dy = screen.y - xy.y
                        feature.getStringProperty("id") to dx * dx + dy * dy
                    }.minByOrNull { it.second }
                select(hit?.first?.let(::StationId))
                true
            }
            ready.addOnCameraIdleListener(idle)
            if (frame == null) ready.addOnMapClickListener(tap)
            view.post { if (!view.isDestroyed) idle.onCameraIdle() }
            onDispose {
                if (!view.isDestroyed) {
                    ready.removeOnCameraIdleListener(idle)
                    if (frame == null) ready.removeOnMapClickListener(tap)
                }
            }
        }
        DisposableEffect(ready, styleRequest, styleUrl, localOnly, fieldsEnabled, stationNames) {
            var active = true
            var usingLocal = false
            layers = null
            fun useLocal(status: BasemapStatus) {
                if (!active || usingLocal) return
                usingLocal = true
                reportStatus(status)
                ready.setStyle(Style.Builder().fromJson("""{"version":8,"sources":{},"layers":[{"id":"offline-ground","type":"background","paint":{"background-color":"#152256"}}]}""")) {
                    if (active) layers = StationLayers(it, fieldsEnabled, stationNames)
                }
            }
            val fallback = Runnable { useLocal(BasemapStatus.Slow) }
            val failure = MapView.OnDidFailLoadingMapListener {
                if (layers == null) useLocal(BasemapStatus.Unavailable)
            }
            view.addOnDidFailLoadingMapListener(failure)
            if (localOnly) {
                useLocal(BasemapStatus.LocalOnly)
            } else {
                val initialLoad = styleRequest == 0
                reportStatus(if (initialLoad) BasemapStatus.Loading else BasemapStatus.Retrying)
                // Give an explicit retry more time, then restore pins even if the network never responds.
                view.postDelayed(fallback, if (initialLoad) 2_000L else retryTimeoutMillis)
                ready.setStyle(styleUrl) {
                    if (active && !usingLocal) {
                        view.removeCallbacks(fallback)
                        layers = StationLayers(it, fieldsEnabled, stationNames)
                        reportStatus(BasemapStatus.Ready)
                    }
                }
            }
            onDispose {
                active = false
                view.removeCallbacks(fallback)
                view.removeOnDidFailLoadingMapListener(failure)
            }
        }
        LaunchedEffect(ready, cameraRequest) {
            cameraTarget?.let { ready.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(it.latitude, it.longitude), cameraZoom)) }
        }
        if (!frame.isNullOrEmpty() && mapSize.width > 0 && mapSize.height > 0) {
            val padding = with(density) { 32.dp.roundToPx() }.coerceAtMost(minOf(mapSize.width, mapSize.height) / 3)
            LaunchedEffect(ready, frame, mapSize, padding) {
                ready.setMaxZoomPreference(13.0)
                val bounds = frameBounds(frame)
                val update = if (bounds.latitudeSpan == 0.0 && bounds.longitudeSpan == 0.0) {
                    CameraUpdateFactory.newLatLngZoom(bounds.center, 13.0)
                } else {
                    CameraUpdateFactory.newLatLngBounds(bounds, padding)
                }
                ready.moveCamera(update)
                reportFrame(frame.map {
                    val screen = ready.projection.toScreenLocation(LatLng(it.latitude, it.longitude))
                    Offset(screen.x, screen.y)
                })
            }
        }
        // The compass sits at the top end, where the accessibility zoom panel goes; it moves below the panel.
        val compassTop = remember(ready) { ready.uiSettings.compassMarginTop }
        LaunchedEffect(ready, compassTopPx) {
            val ui = ready.uiSettings
            ui.setCompassMargins(ui.compassMarginLeft, compassTop + compassTopPx, ui.compassMarginRight, ui.compassMarginBottom)
        }
        LaunchedEffect(ready, margin) {
            val ui = ready.uiSettings
            ui.setAttributionMargins(ui.attributionMarginLeft, ui.attributionMarginTop, ui.attributionMarginRight, margin)
            ui.setLogoMargins(ui.logoMarginLeft, ui.logoMarginTop, ui.logoMarginRight, margin)
        }
    }
    LaunchedEffect(layers, pins, selectedId) { layers?.update(pins, selectedId) }
    LaunchedEffect(layers, showCurrentStations) { layers?.showCurrentStations(showCurrentStations) }
    LaunchedEffect(layers, fields) { layers?.fields?.update(fields) }
    LaunchedEffect(layers, fix) { layers?.updateFix(fix) }
    AndroidView(factory = { view }, modifier = if (frame == null) modifier else modifier.onSizeChanged { mapSize = it })
}

private fun wrap(longitude: Double): Double = ((longitude + 180) % 360 + 360) % 360 - 180

private fun frameBounds(points: List<Coordinate>): LatLngBounds {
    val longitudes = points.map { wrap(it.longitude) }.sorted()
    // Leave the largest empty stretch of longitude offscreen, including at places that cross the antimeridian.
    val circle = longitudes + (longitudes.first() + 360.0)
    val gap = longitudes.indices.maxBy { circle[it + 1] - circle[it] }
    val wraps = gap != longitudes.lastIndex
    return LatLngBounds.from(points.maxOf { it.latitude }, circle[gap] + if (wraps) 360.0 else 0.0,
        points.minOf { it.latitude }, if (wraps) circle[gap + 1] else longitudes.first())
}
