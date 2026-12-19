package io.openwaters.slackwater.android.detail

import io.openwaters.slackwater.android.stations.ROTATION_SYMBOL
import io.openwaters.slackwater.android.core.tour.TourStep
import android.text.format.DateFormat
import android.content.res.Resources
import io.openwaters.slackwater.TidePoint
import io.openwaters.slackwater.android.R
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.platform.*
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.zIndex
import kotlinx.coroutines.flow.conflate
import androidx.compose.ui.semantics.*
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import io.openwaters.slackwater.android.core.prediction.ChartModel
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.prediction.PreparedTide
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.core.timeline.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.*

@Composable
internal fun TimelineCanvas(
    station: StationIdentity,
    series: PredictionSeries,
    days: List<TimelineDay>,
    selected: Instant,
    now: Instant,
    modifier: Modifier = Modifier,
    thresholdKnots: Double = 0.5,
    alertMoments: List<Instant> = emptyList(),
    useFeet: Boolean = false,
    speedUnit: SpeedUnitKind = SpeedUnitKind.KNOTS,
    bearingDegrees: Boolean = false,
    approximate: Boolean = false,
    showSky: Boolean = true,
    controlsVisible: Boolean = true,
    pageScrolling: Boolean = false,
    skyHeader: SkyHeader? = null,
    onTarget: (Instant) -> Unit = {},
    onNow: () -> Unit = {},
    fixedWindow: Boolean = false,
    chartModel: ChartModel? = null,
    modelYear: Int = now.atZone(ZoneOffset.UTC).year,
    parked: Boolean = false,
    bleed: Dp = 0.dp,
    /** How far the strip and sky paint past their own box under a side safe area; the time axis stays in the box. */
    paintStart: Dp = 0.dp,
    paintEnd: Dp = 0.dp,
    pageTop: Dp = 0.dp,
    inputModifier: (String) -> Modifier = { Modifier },
    /** Where the source's prediction is known to end, which the fog thickens toward (scrubber §12.6). */
    predictionEnd: Instant? = null,
    /**
     * For tests: called on the main thread with each moment the off-main lead worker has finished with, whether it read
     * the model there, left it to the turns, or dropped a reading the selection had moved past. A worker that reads
     * nothing new changes nothing on screen, so a test waits on this instead. The worker takes it when it starts.
     */
    onLeadWorked: ((Instant) -> Unit)? = null,
    /**
     * Draws a current as its hodograph in place of the strip (current charts §10), with the same lead, commentary and
     * stops. [hodographInput] is the timeline input for it, given the instant on the path under a tap, in pixels.
     */
    hodograph: Boolean = false,
    hodographInput: ((String, (androidx.compose.ui.geometry.Offset) -> Instant?) -> Modifier)? = null,
    observations: List<TidePoint> = emptyList(),
) {
    val resources = LocalContext.current.resources
    val locale = LocalConfiguration.current.locales[0]
    val zone = remember(station.timezone) {
        station.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneOffset.UTC
    }
    val clock24 = DateFormat.is24HourFormat(LocalContext.current)
    val clock = remember(locale, clock24) {
        DateTimeFormatter.ofPattern(
            DateFormat.getBestDateTimePattern(
                locale,
                if (clock24) "Hm" else "hm"
            ), locale
        )
    }
    val date = remember(locale) {
        DateTimeFormatter.ofPattern(
            DateFormat.getBestDateTimePattern(
                locale,
                "MMMd"
            ), locale
        )
    }
    val scene = remember(series, days, thresholdKnots, showSky, predictionEnd) {
        ChartScene(
            series,
            days,
            thresholdKnots,
            showSky,
            predictionEnd
        )
    }
    val first = scene.points.firstOrNull()?.at
    val last = scene.points.lastOrNull()?.at
    val skyScene by produceState<SkyScene?>(null, station.id, first, last, days) {
        if (first != null && last != null && station.latitude in -90.0..90.0 && station.longitude in -180.0..180.0) {
            value = withContext(Dispatchers.Default) {
                SkyScene(
                    station.latitude,
                    station.longitude,
                    first,
                    last,
                    days
                )
            }
        }
    }
    val latestTime by rememberUpdatedState(selected)
    // The sun and moon are placed with the frame that draws them, so they move in step with the curve. Placed on
    // another thread they land a frame or more late and stutter against the strip. Frames keep coming with the
    // bodies off: the gradient and eclipse shading still follow the sun (scrubber §14).
    val skyBucket = selected.epochSecond / 10
    val bodies = remember(skyScene, skyBucket, showSky) { skyScene?.frame(Instant.ofEpochSecond(skyBucket * 10), stars = false, showPlanets = showSky) }
    // The star field costs too much for the main thread on every frame of a drag, and a late star does not show.
    // It outlives a rebuilt scene, so the stars stay up until the new scene places them.
    var starField by remember(station.id) { mutableStateOf<Pair<Long, List<SkyStar>>?>(null) }
    LaunchedEffect(skyScene) {
        val source = skyScene ?: return@LaunchedEffect
        snapshotFlow { latestTime.epochSecond / 10 }.conflate().collect { bucket ->
            val field = withContext(Dispatchers.Default) { source.stars(Instant.ofEpochSecond(bucket * 10)) }
            starField = bucket to field
        }
    }
    val sky = remember(bodies, starField) { bodies?.copy(stars = starField?.second.orEmpty()) }
    // A subordinate tide's curve is prepared by the engine once for the loaded window, off the main thread (scrubber
    // §12.1): first the day around the selection, so the lead reads from it soon after the page opens or jumps, then
    // the rest of the window. Each preparation joins the curve already prepared and covers only what it doesn't, so a
    // new week costs a week's preparation, and drops the pieces the window no longer shows.
    val tideModel = chartModel as? ChartModel.Tide
    var prepared by remember(tideModel) { mutableStateOf<PreparedTide?>(null) }
    LaunchedEffect(tideModel, first, last) {
        if (tideModel?.subordinate != true || first == null || last == null) return@LaunchedEffect
        prepared = prepared?.trimmedTo(first, last)
        val near = latestTime.coerceIn(first, last)
        for ((from, to) in listOf(near.minusSeconds(NEAR_CURVE_SECONDS) to near.plusSeconds(NEAR_CURVE_SECONDS), first to last)) {
            val known = prepared
            if (known != null && known.covers(from) && known.covers(to)) continue
            withContext(Dispatchers.Default) { tideModel.prepared(from, to, known) }?.let { prepared = it }
        }
    }
    // A harmonic or fitted tide's height at one moment is cheap enough for the frame that shows it, and so is a
    // subordinate tide's from its prepared curve (#247), so the lead reads the exact height on every frame of a drag,
    // never the interpolation (scrubber §9.1, §12.1).
    val framedModel = remember(tideModel, prepared) {
        if (tideModel?.subordinate == true) prepared?.let(tideModel::framed) else tideModel
    }
    val framed = remember(scene, selected, framedModel, useFeet, speedUnit, bearingDegrees, locale) {
        scene.lead(selected, useFeet, speedUnit, bearingDegrees, locale, framedModel)
    }
    // A current is read off the main thread, and so is a subordinate tide at a moment its curve doesn't cover: before
    // it is prepared, or past it. Its reading shows once it lands for the same moment.
    val offMainModel = chartModel?.takeUnless { it === tideModel && !tideModel.subordinate }
    val latestPrepared by rememberUpdatedState(prepared)
    var precise by remember(scene, offMainModel, useFeet, speedUnit, bearingDegrees, locale) {
        mutableStateOf<Pair<Instant, ChartLead>?>(null)
    }
    // A new week rebuilds the scene, and its state word and turns with it, but a tide model gives the same height at the
    // same moment. That height stays over the new scene's reading until the model is asked again, so the lead does not
    // flip to the interpolated height meanwhile (scrubber §9.1). A current's model reading also decides its state and
    // set, so it is not carried apart from them.
    var exactValue by remember(offMainModel, useFeet, speedUnit, bearingDegrees, locale) {
        mutableStateOf<Pair<Instant, String>?>(null)
    }
    LaunchedEffect(scene, offMainModel, useFeet, speedUnit, bearingDegrees, locale) {
        if (offMainModel != null) snapshotFlow { latestTime }.conflate().collect { at ->
            if (latestPrepared?.height(at) == null) {
                val reading = withContext(Dispatchers.Default) {
                    scene.lead(
                        at,
                        useFeet,
                        speedUnit,
                        bearingDegrees,
                        locale,
                        offMainModel
                    )
                }
                if (latestTime == at) {
                    precise = at to reading
                    if (offMainModel is ChartModel.Tide && reading.value.isNotEmpty()) exactValue = at to reading.value
                }
            }
            onLeadWorked?.invoke(at)
        }
    }
    val lead = precise?.takeIf { it.first == selected }?.second
        ?: exactValue?.takeIf { it.first == selected && framed.value.isNotEmpty() }?.let { framed.copy(value = it.second) }
        ?: framed
    val reach by produceState(false, chartModel, modelYear, zone) {
        value = false
        if (chartModel is ChartModel.Current) value =
            withContext(Dispatchers.Default) { chartModel.isReach(modelYear, zone) }
    }
    val stateWord = if (lead.rotaryUnknown) "" else localizedState(lead.state, resources)
    val glyph = when {
        lead.rotaryUnknown -> ROTATION_SYMBOL
        lead.set.isNotEmpty() -> "↑"
        lead.state.startsWith("High") -> "⤒"
        lead.state.startsWith("Low") -> "⤓"
        lead.state.startsWith("Rising") -> "↗"
        lead.state.startsWith("Falling") -> "↘"
        lead.state == "Slack" -> "→│←"
        scene.derived && lead.state == "Flooding" -> "→"
        scene.derived && lead.state == "Ebbing" -> "←"
        else -> ""
    }
    val relativeDays =
        listOf(R.string.panel_yesterday, R.string.panel_today, R.string.panel_tomorrow).map(
            resources::getString
        )
    val local = selected.atZone(zone)
    val timeText = clock.format(local)
    val dateTime =
        date.format(local) + " · " + (if (timeText.length > 1 && !timeText[1].isDigit()) "\u2007" else "") + timeText
    val unitName = when (lead.unit) {
        "m" -> R.string.spoken_metres
        "ft" -> R.string.spoken_feet
        "kn" -> R.string.spoken_knots
        "km/h" -> R.string.spoken_kilometres_per_hour
        "m/s" -> R.string.spoken_metres_per_second
        else -> null
    }?.let(resources::getString).orEmpty()
    val description = listOf(
        stateWord,
        lead.set,
        lead.value,
        unitName,
        dateTime.replace("\u2007", ""),
        DateTimeFormatter.ofPattern("z", locale).format(local)
    ).filter(String::isNotBlank).joinToString(", ")
    val candidate = scene.commentary(selected)
    val density = LocalDensity.current
    val extra = (160f * (density.fontScale - 1)).coerceAtLeast(0f)
    val peakRow =
        reach && scene.water.any { it.stop.turning }
    val height = (if (peakRow) 433 else 413) + extra
    val resolver = LocalContext.current.contentResolver
    val reduceMotion = remember(resolver) {
        android.provider.Settings.Global.getFloat(
            resolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) == 0f
    }
    var leadSize by remember { mutableStateOf(IntSize.Zero) }
    val starsDrawn = showSky && sky?.stars?.isNotEmpty() == true
    val twinkle = produceState(0.0, starsDrawn, reduceMotion) {
        if (!reduceMotion && starsDrawn) while (true) {
            value = android.os.SystemClock.uptimeMillis() / 1000.0
            kotlinx.coroutines.delay(125)
        } else value = 0.0
    }
    // The strip's distance below its parent's content, which with the parent's [pageTop] padding is how far the
    // sky paints back up to reach the top of the page.
    var rise by remember { mutableFloatStateOf(0f) }
    // Under its siblings, so the sky it paints above itself sits behind the station header.
    BoxWithConstraints(
        Modifier.zIndex(-1f).bleed(bleed).onPlaced { rise = it.positionInParent().y.coerceAtLeast(0f) }
            .testTag(if (sky != null && starField?.first == skyBucket) "detailSkyReady" else "detailSkyPending").fillMaxWidth()
            .tourAnchor(TourStep.STARS)
            .height(height.dp).background(Color(0xff06182c))
    ) {
        val width = maxWidth.value
        // In right-to-left the start side is the right. The extra unit covers rounding at fractional densities.
        val ltr = LocalLayoutDirection.current == LayoutDirection.Ltr
        val startPaint = if (paintStart > 0.dp) paintStart.value + 1 else 0f
        val endPaint = if (paintEnd > 0.dp) paintEnd.value + 1 else 0f
        val paintLeft = -(if (ltr) startPaint else endPaint)
        val paintRight = width + (if (ltr) endPaint else startPaint)
        // The vertical fit covers every hour the curve paints, so a turn under a side inset is not cut off.
        val fitWidth = 2 * maxOf(width / 2 - paintLeft, paintRight - width / 2)
        val stop = candidate?.takeIf {
            !fixedWindow || first != null && last != null &&
                    TimelineWindow(first, last).clamp(it.at, width.toDouble()) == it.at
        }
        val warning = lead.rate?.let { Color(warningInk(it, sky)) }
        // Continuous chunks share a decoded model. A bounded source publishes a whole replacement block.
        val scale = key(station.id, if (fixedWindow) series else chartModel) {
            var held by remember { mutableStateOf(scene.fit(selected, fitWidth, fixedWindow, observations)) }
            var heldPair by remember { mutableStateOf(scene.thresholdLines) }
            // A changed threshold moves the pair, so it adopts the new fit outright: where the pair sits against the
            // plot edge is the reading. A new chunk alone does not refit.
            LaunchedEffect(selected, fitWidth, scene.thresholdLines, observations) {
                val next = scene.fit(selected, fitWidth, fixedWindow, observations)
                if (heldPair != scene.thresholdLines || held.shouldAdopt(next, if (scene.tide) 1.06 else 1.05)) held = next
                heldPair = scene.thresholdLines
            }
            val tween = tween<Float>(if (reduceMotion) 0 else 300, easing = Easing { it * it * (3 - 2 * it) })
            val centre by animateFloatAsState(held.centre, tween, label = "Plot centre")
            val half by animateFloatAsState(held.half, tween, label = "Plot span")
            ChartScale(centre, half)
        }
        Canvas(Modifier.fillMaxSize()) {
            drawIntoCanvas { canvas ->
                val native = canvas.nativeCanvas
                native.save()
                native.scale(density.density, density.density)
                ChartDrawing(native, width, selected, now, paintLeft, paintRight).sky(
                    sky, 186f + extra, twinkle.value,
                    leadSize.width / density.density, leadSize.height / density.density, bodies = showSky,
                    rise = rise / density.density + pageTop.value, floor = height
                )
                native.restore()
            }
        }
        // Clipped to the box widened by the paint extensions, so the strip runs on under a side safe area while its
        // layout, and so its centre line and touch area, stay on the page's content.
        val unit = density.density
        val leftPx = ceil(-paintLeft * unit).toInt()
        val rightPx = ceil((paintRight - width) * unit).toInt()
        // The rings fit the fastest water loaded at this station so far: a slower week leaves them where they are, and
        // only a faster one steps them out.
        var heldPeak by remember(station.id) { mutableDoubleStateOf(0.0) }
        val loadedPeak = remember(series) { (series as? PredictionSeries.Current)?.points?.maxOfOrNull { it.magnitudeKnots } ?: 0.0 }
        val peak = max(heldPeak, loadedPeak)
        SideEffect { heldPeak = peak }
        // A moment with no vector, such as the edge of the loaded data, keeps the last hodograph rather than dropping
        // to the strip while the switch still reads Hodograph.
        var lastShape by remember(station.id) { mutableStateOf<Hodograph?>(null) }
        val computed = if (hodograph) remember(scene, selected, zone, thresholdKnots, speedUnit, alertMoments, peak) {
            Hodograph.of(scene, selected, zone, thresholdKnots, speedUnit, alertMoments, peak)
        } else null
        SideEffect { if (computed != null) lastShape = computed }
        // The selected vector draws to the lead's own reading, so the arrow and the words above it agree.
        val bearing = lead.bearing
        val knots = lead.knots
        // Remembered, so the hour labels laid out for it below are only laid out again when it changes.
        val source = computed ?: lastShape.takeIf { hodograph }
        val shape = remember(source, bearing, knots) {
            source?.let {
                if (bearing == null || knots == null) it
                else it.withSelected(knots * sin(Math.toRadians(bearing)), knots * cos(Math.toRadians(bearing)))
            }
        }
        val hasPlanets = showSky && sky != null && sky.planets.isNotEmpty()
        var eventBounds by remember { mutableStateOf(Rect.Zero) }
        var nowBounds by remember { mutableStateOf(Rect.Zero) }
        val leadRows = remember { mutableStateMapOf<String, Rect>() }
        fun leadRow(key: String) = Modifier.onPlaced {
            val half = it.size.width / unit / 2
            val top = it.positionInParent().y / unit + 12
            leadRows[key] = Rect(width / 2 - half, top, width / 2 + half, top + it.size.height / unit)
        }
        if (hasPlanets) {
            val above = rise / unit
            val controls = buildList {
                addAll(leadRows.filterKeys { it != "value" || lead.value.isNotEmpty() }.values)
                skyHeader?.let { addAll(it.bounds(unit, bleed.value, above)) }
                if (!eventBounds.isEmpty) add(eventBounds)
                if (!nowBounds.isEmpty) add(nowBounds)
                for (alert in alertMoments) {
                    val x = width / 2 + (alert.toEpochMilli() - selected.toEpochMilli()) / 200000f
                    add(Rect(x - 5, 156 + extra, x + 5, 170 + extra))
                }
            }
            val bottom = if (shape != null) HodographGeometry.TOP + extra else 186f + extra - SKY_OVERLAP
            PlanetLayer(sky, width, 186f + extra, controls, controlsVisible && !pageScrolling, above, bottom)
        }
        if (shape != null) {
            val geometry = HodographGeometry(width, HodographGeometry.TOP + extra, HodographGeometry.BOTTOM + extra, shape.extentKnots)
            val compass = stringArrayResource(R.array.pdf_compass).let { listOf(it[0], it[4], it[8], it[12]) }
            val latest by rememberUpdatedState(shape)
            val hit = { point: androidx.compose.ui.geometry.Offset ->
                latest.hit(geometry, point.x / unit, point.y / unit)?.at
            }
            // The lead's own unit symbols, so a ring reads as the speed above it does.
            val symbol = when (speedUnit) {
                SpeedUnitKind.KNOTS -> "kn"; SpeedUnitKind.KILOMETRES_PER_HOUR -> "km/h"; SpeedUnitKind.METRES_PER_SECOND -> "m/s"
            }
            val labelLayout = remember(shape, geometry.cx, geometry.cy, geometry.radius, width, zone, locale, clock24,
                compass, symbol) {
                val pen = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                layoutHodograph(shape, geometry, width, zone, locale, clock24, compass, symbol) { text, size ->
                    pen.textSize = size
                    pen.measureText(text)
                }
            }
            Canvas(Modifier.fillMaxSize().testTag("detailHodograph").semantics { this[HodographLayoutKey] = labelLayout }
                .then(modifier).then(hodographInput?.invoke(description, hit) ?: inputModifier(description))) {
                drawIntoCanvas { canvas ->
                    val native = canvas.nativeCanvas
                    native.save()
                    native.scale(density.density, density.density)
                    drawHodograph(native, shape, geometry, labelLayout, now, locale, symbol, compass)
                    native.restore()
                }
            }
        } else Canvas(Modifier.fillMaxSize().drawWithContent { clipRect(left = paintLeft * unit,
            right = size.width + (paintRight - width) * unit) { this@drawWithContent.drawContent() } }
            .then(modifier).then(inputModifier(description))
            // The plot draws in a buffer of its own, widened by the paint extensions so it holds them too. Its halos
            // erase to whatever lies behind it, and a saveLayer would serve, but Android 8.0's renderer drops thin
            // ink drawn over a saveLayer's transparent pixels, such as an upper threshold line above the curve.
            .layout { measurable, constraints ->
                val wide = measurable.measure(Constraints.fixed(constraints.maxWidth + leftPx + rightPx,
                    constraints.maxHeight))
                layout(constraints.maxWidth, constraints.maxHeight) { wide.place(-leftPx, 0) }
            }
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) {
            drawIntoCanvas { canvas ->
                val native = canvas.nativeCanvas
                native.save()
                native.translate(leftPx.toFloat(), 0f)
                native.scale(density.density, density.density)
                val drawing = ChartDrawing(native, width, selected, now, paintLeft, paintRight)
                native.translate(0f, extra)
                drawing.plot(
                    scene,
                    scale,
                    days,
                    zone,
                    locale,
                    clock,
                    useFeet,
                    speedUnit,
                    peakRow,
                    alertMoments,
                    skyScene?.peaks.orEmpty(),
                    showSky,
                    controlsVisible && stop != null,
                    parked,
                    relativeDays,
                    offscreen = true,
                    observations = observations,
                )
                native.restore()
            }
        }
        Column(
            Modifier.align(Alignment.TopCenter).onSizeChanged { leadSize = it }.tourAnchor(TourStep.READ)
            .padding(top = 12.dp).clearAndSetSemantics { contentDescription = description },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(leadRow("state"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                if (stateWord.isNotEmpty()) Text(
                    stateWord,
                    color = warning ?: Color.White,
                    style = MaterialTheme.typography.labelLarge
                )
                val ink = when {
                    warning != null -> warning
                    approximate -> Color(0xffef6f4a)
                    // A set that is unknown has no flood or ebb colour.
                    lead.rotaryUnknown -> Color.White
                    lead.state == "Slack" -> Color(0xff88b868)
                    lead.state.startsWith("High") || lead.state.startsWith("Rising") -> Color(
                        0xff2dd4bf
                    )

                    lead.state.startsWith("Low") || lead.state.startsWith("Falling") -> Color(
                        0xfffbbf24
                    )

                    lead.state.lowercase().contains("ebb") -> Color(0xffe8a33d)
                    else -> Color(0xff4a9fd8)
                }
                if (glyph.isNotEmpty()) Text(
                    glyph,
                    Modifier.rotate((lead.bearing ?: 0.0).toFloat()),
                    color = ink
                )
                if (lead.set.isNotBlank()) Text(
                    lead.set,
                    color = ink,
                    style = MaterialTheme.typography.labelLarge
                )
            }
            if (lead.value.isNotEmpty()) Row(leadRow("value"),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                val ink = if (approximate) Color(0xffef6f4a) else Color.White
                Text(
                    (if (approximate) "~" else "") + lead.value,
                    fontSize = 44.sp,
                    lineHeight = 48.sp,
                    fontWeight = FontWeight.Medium,
                    color = ink
                )
                Text(lead.unit, Modifier.padding(bottom = 4.dp), fontSize = 21.sp, color = ink)
            }
            Text(dateTime, leadRow("date"), color = Color.White, style = MaterialTheme.typography.labelMedium)
        }
        // Measure the same ink while scrubbing so the dots do not jump when the pills appear.
        if (controlsVisible || hasPlanets) {
            val away = !io.openwaters.slackwater.android.core.timeline.isNearSessionNow(selected, now)
            val pillTop = (112f + extra).dp
            ChartPillRow(
                Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(top = pillTop, start = 8.dp, end = 8.dp),
                visible = controlsVisible,
                onBounds = { event, jump ->
                    eventBounds = event
                    nowBounds = jump
                },
                top = pillTop.value,
                nowOnLeft = selected > now,
                hasCommentary = stop != null,
                commentary = { inkBounds ->
                    if (stop != null) {
                        val duration = Duration.between(selected, stop.at).toMinutes().coerceAtLeast(0)
                        val countdown =
                            if (duration < 60) "${duration}m" else "${duration / 60}h ${duration % 60}m"
                        val prefix =
                            if (approximate && stop.stop != ChartStop.Sunrise && stop.stop != ChartStop.Sunset) "~" else ""
                        val pillInk = if (stop.stop == ChartStop.Rise || stop.stop == ChartStop.Fall) {
                            val i = scene.points.binarySearchBy(stop.at) { it.at }
                            Color(warningInk(scene.points.getOrNull(i)?.strength ?: 0.6, sky))
                        } else Color.White
                        val text = listOf(
                            prefix + resources.getString(stop.stop.resource()),
                            stop.stop.glyph,
                            countdown
                        ).filter { it.isNotBlank() }.joinToString(" ")
                        // The pill is compact; its label names the whole event and reads the duration in full,
                        // "Minimum ebb current in 4 hours, 36 minutes" (scrubber §10).
                        val spoken = resources.getString(when (stop.stop) {
                            ChartStop.High -> R.string.spoken_high
                            ChartStop.Low -> R.string.spoken_low
                            ChartStop.Rise -> R.string.spoken_rise
                            ChartStop.Fall -> R.string.spoken_fall
                            ChartStop.Slack -> R.string.spoken_slack
                            ChartStop.Flood -> R.string.spoken_max_flood
                            ChartStop.Ebb -> R.string.spoken_max_ebb
                            ChartStop.MinFlood -> R.string.spoken_min_flood
                            ChartStop.MinEbb -> R.string.spoken_min_ebb
                            ChartStop.Close -> R.string.chart_closes
                            ChartStop.Open, ChartStop.Sunrise, ChartStop.Sunset -> stop.stop.resource()
                        })
                        val spokenDuration = spokenDuration(duration, locale)
                        ChartPill(
                            text,
                            resources.getString(R.string.chart_in, spoken, spokenDuration),
                            if (controlsVisible) Modifier.testTag("detailCommentary") else null,
                            inkBounds, pillInk,
                        ) { onTarget(stop.at) }
                    }
                },
                now = { inkBounds ->
                    if (away) {
                        val word = resources.getString(R.string.chart_now)
                        ChartPill(
                            if (selected > now) "‹ $word" else "$word ›",
                            resources.getString(R.string.chart_return),
                            if (controlsVisible) Modifier.testTag("detailNow") else null, inkBounds,
                            onClick = onNow,
                        )
                    }
                },
            )
        }
    }
}

/** How far either side of the selection a subordinate tide's first prepared curve reaches. */
private const val NEAR_CURVE_SECONDS = 12 * 3600L

/** Widens a child past its parent's horizontal padding, so the strip runs to the edges of the page. */
private fun Modifier.bleed(side: Dp) = if (side == 0.dp) this else layout { measurable, constraints ->
    val extra = side.roundToPx() * 2
    val placeable = measurable.measure(constraints.copy(
        minWidth = if (constraints.hasBoundedWidth) constraints.minWidth + extra else constraints.minWidth,
        maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth + extra else constraints.maxWidth,
    ))
    layout((placeable.width - extra).coerceAtLeast(0), placeable.height) { placeable.place(-side.roundToPx(), 0) }
}

@Composable
private fun ChartPillRow(
    modifier: Modifier,
    visible: Boolean,
    onBounds: (Rect, Rect) -> Unit,
    top: Float,
    nowOnLeft: Boolean,
    hasCommentary: Boolean,
    commentary: @Composable (Modifier) -> Unit,
    now: @Composable (Modifier) -> Unit,
) {
    val density = LocalDensity.current
    // Only the painted pill obscures the sky. The rest of its 48 dp touch target is transparent.
    var eventInk by remember { mutableStateOf(IntSize.Zero) }
    var jumpInk by remember { mutableStateOf(IntSize.Zero) }
    // Scrubber §10 caps the pills at the first accessibility size while the reading keeps scaling.
    CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(1.3f))) {
        Layout(
            content = {
                Box { commentary(Modifier.onSizeChanged { eventInk = it }) }
                Box { now(Modifier.onSizeChanged { jumpInk = it }) }
            },
            modifier = modifier,
        ) { children, constraints ->
            val width = constraints.maxWidth
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val gap = 4.dp.roundToPx()
            val nowLimit = if (hasCommentary) width / 2 else width
            val jump = children[1].measure(loose.copy(maxWidth = nowLimit))
            val edge = if (jump.width > 0) jump.width + gap else 0
            val event = children[0].measure(loose.copy(maxWidth = (width - edge).coerceAtLeast(0)))
            val height = maxOf(event.height, jump.height)
            // Keep the commentary centered unless the Now pill needs part of that space.
            val center = (width - event.width) / 2
            val x = if (nowOnLeft) maxOf(center, edge) else minOf(center, width - edge - event.width)
            layout(width, height) {
                val jumpX = if (nowOnLeft) 0 else width - jump.width
                fun bounds(left: Int, buttonWidth: Int, ink: IntSize): Rect {
                    if (buttonWidth == 0) return Rect.Zero
                    val unit = density.density
                    val start = 8 + (left + (buttonWidth - ink.width) / 2) / unit
                    val y = top + (height - ink.height) / 2 / unit
                    return Rect(start, y, start + ink.width / unit, y + ink.height / unit)
                }
                onBounds(bounds(x, event.width, eventInk), bounds(jumpX, jump.width, jumpInk))
                if (!visible) return@layout
                event.place(x, (height - event.height) / 2)
                // The time axis always advances to the right, including in RTL.
                jump.place(jumpX, (height - jump.height) / 2)
            }
        }
    }
}

@Composable
private fun ChartPill(
    text: String,
    spoken: String,
    modifier: Modifier?,
    inkBounds: Modifier,
    ink: Color = Color.White,
    onClick: () -> Unit
) {
    TextButton(
        onClick,
        (modifier?.semantics { contentDescription = spoken } ?: Modifier.clearAndSetSemantics {})
            .heightIn(min = 48.dp),
        enabled = modifier != null,
        shape = CircleShape,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
    ) {
        Text(
            text,
            inkBounds.background(Color(0xc0253951), CircleShape)
                .padding(horizontal = 10.dp, vertical = 5.dp),
            color = ink,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun ChartStop.resource() = when (this) {
    ChartStop.High -> R.string.chart_high
    ChartStop.Low -> R.string.chart_low
    ChartStop.Flood -> R.string.chart_max_flood
    ChartStop.Ebb -> R.string.chart_max_ebb
    ChartStop.MinFlood -> R.string.chart_min_flood
    ChartStop.MinEbb -> R.string.chart_min_ebb
    ChartStop.Rise -> R.string.chart_fast_rise
    ChartStop.Fall -> R.string.chart_fast_fall
    ChartStop.Slack -> R.string.card_slack
    ChartStop.Open, ChartStop.Close -> R.string.chart_window
    ChartStop.Sunrise -> R.string.panel_rise
    ChartStop.Sunset -> R.string.panel_set
}

private fun localizedState(state: String, resources: Resources): String {
    val id = when (state.substringBefore(' ')) {
        "High" -> R.string.chart_high
        "Low" -> R.string.chart_low
        "Max" -> if (state.endsWith("flood")) R.string.chart_max_flood else R.string.chart_max_ebb
        "Minimum" -> if (state.endsWith("flood")) R.string.chart_min_flood else R.string.chart_min_ebb
        "Slack" -> R.string.card_slack
        "Flooding" -> R.string.card_flooding
        "Ebbing" -> R.string.card_ebbing
        "Rising" -> R.string.card_rising
        "Falling" -> R.string.card_falling
        else -> R.string.card_unavailable
    }
    return resources.getString(id) + if (state.startsWith("Rising ") || state.startsWith("Falling ")) " " + state.substringAfter(
        ' '
    ) else ""
}

/** A countdown in full words, as many units as it needs up to hours and minutes: "1 hour, 15 minutes". */
internal fun spokenDuration(minutes: Long, locale: java.util.Locale): String {
    val hours = minutes / 60
    val rest = minutes % 60
    val measures = listOfNotNull(
        if (hours > 0) android.icu.util.Measure(hours, android.icu.util.MeasureUnit.HOUR) else null,
        if (rest > 0 || hours == 0L) android.icu.util.Measure(rest, android.icu.util.MeasureUnit.MINUTE) else null,
    )
    return android.icu.text.MeasureFormat.getInstance(locale, android.icu.text.MeasureFormat.FormatWidth.WIDE)
        .formatMeasures(*measures.toTypedArray())
}
