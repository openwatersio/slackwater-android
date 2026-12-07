package io.openwaters.slackwater.android.map

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.res.Configuration
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import androidx.core.os.HandlerCompat
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.max

/**
 * The map's bottom row: the locate button at the start, the list button at the end, and the legend centred between them,
 * as iOS list §10 puts the legend at the bottom of the map pane. Both sides reserve the wider button's width, so the
 * legend stays centred on the pane when the list button is absent. A legend whose widest entry can't fit between the
 * buttons (large text, a narrow screen, a long translation) sits above the row instead, centred on the pane.
 */
@Composable
internal fun MapBottomRow(start: @Composable () -> Unit, legend: @Composable () -> Unit, end: (@Composable () -> Unit)?,
                          modifier: Modifier = Modifier) {
    val gap = 8.dp
    Layout(contents = listOf(start, legend, end ?: {}), modifier = modifier) { (starts, legends, ends), constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val startPlaced = starts.map { it.measure(loose) }
        val endPlaced = ends.map { it.measure(loose) }
        val side = (startPlaced + endPlaced).maxOfOrNull { it.width } ?: 0
        val width = constraints.maxWidth
        val between = (width - 2 * (side + gap.roundToPx())).coerceAtLeast(0)
        val legendMeasurable = legends.single()
        // The legend's minimum width is its widest unbroken entry (see LegendEntries).
        val inRow = legendMeasurable.minIntrinsicWidth(Constraints.Infinity) <= between
        val legendPlaced = legendMeasurable.measure(loose.copy(maxWidth = if (inRow) between else width))
        val buttonsHeight = (startPlaced + endPlaced).maxOfOrNull { it.height } ?: 0
        val rowHeight = if (inRow) max(buttonsHeight, legendPlaced.height) else buttonsHeight
        val above = if (inRow) 0 else legendPlaced.height + gap.roundToPx()
        layout(width, above + rowHeight) {
            fun centred(height: Int) = above + (rowHeight - height) / 2
            startPlaced.forEach { it.placeRelative(0, centred(it.height)) }
            endPlaced.forEach { it.placeRelative(width - it.width, centred(it.height)) }
            val x = (width - legendPlaced.width) / 2
            legendPlaced.placeRelative(x, if (inRow) centred(legendPlaced.height) else 0)
        }
    }
}

/**
 * The legend pill: the tide and current entries, side by side where they fit and one under the other where they don't,
 * then "Not for navigation", which wraps. The whole pill is one button that opens Settings.
 */
@Composable
internal fun MapLegend(tides: String, currents: String, disclaimer: String, spoken: String, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = MaterialTheme.shapes.large, tonalElevation = 6.dp,
        modifier = Modifier.heightIn(min = 48.dp).testTag("map-disclaimer").semantics { contentDescription = spoken }) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            LegendEntries {
                for (entry in listOf(tides, currents)) {
                    Text(entry, Modifier.testTag("map-legend-entry"), style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.Center)
                }
            }
            Text(disclaimer, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
        }
    }
}

/**
 * Lays the legend's entries side by side when they fit, else one under the other. Its minimum width is its widest entry
 * on one line, not the widest word, so [MapBottomRow] keeps an entry whole between the buttons or moves the legend above
 * them. An entry wider than the whole row still wraps rather than being cut off.
 */
@Composable
private fun LegendEntries(content: @Composable () -> Unit) {
    val gap = 12.dp
    Layout(content, measurePolicy = remember {
        object : MeasurePolicy {
            override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
                val spacing = gap.roundToPx()
                val natural = measurables.sumOf { it.maxIntrinsicWidth(Constraints.Infinity) } + spacing * (measurables.size - 1)
                val sideBySide = natural <= constraints.maxWidth
                val placeables = measurables.map { it.measure(Constraints(maxWidth = constraints.maxWidth)) }
                val width = if (sideBySide) placeables.sumOf { it.width } + spacing * (placeables.size - 1)
                else placeables.maxOf { it.width }
                val height = if (sideBySide) placeables.maxOf { it.height } else placeables.sumOf { it.height }
                val boxWidth = width.coerceIn(constraints.minWidth, constraints.maxWidth)
                return layout(boxWidth, height) {
                    var x = (boxWidth - width) / 2
                    var y = 0
                    for (placeable in placeables) {
                        if (sideBySide) {
                            placeable.placeRelative(x, (height - placeable.height) / 2)
                            x += placeable.width + spacing
                        } else {
                            placeable.placeRelative((boxWidth - placeable.width) / 2, y)
                            y += placeable.height
                        }
                    }
                }
            }

            override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int =
                measurables.maxOf { it.maxIntrinsicWidth(height) }

            override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int =
                measurables.sumOf { it.maxIntrinsicWidth(height) } + gap.roundToPx() * (measurables.size - 1)
        }
    })
}

/** An enabled accessibility service, as much of it as decides whether the map needs zoom buttons. */
internal data class EnabledService(val feedback: Int, val capabilities: Int)

/**
 * Whether the map shows its zoom buttons and "Stations in view": only for people who can't pinch. That is a screen
 * reader (touch exploration, or spoken or braille feedback), a service that performs gestures for its user (Switch
 * Access, Samsung's Universal Switch, Voice Access, and any automation app that does the same), or a hardware keyboard.
 * A service that only reads the screen, such as a password manager filling a form, doesn't count.
 */
internal fun zoomControlsNeeded(touchExploration: Boolean, services: List<EnabledService>, hardKeyboard: Boolean): Boolean =
    touchExploration || hardKeyboard || services.any { service ->
        service.feedback and (AccessibilityServiceInfo.FEEDBACK_SPOKEN or AccessibilityServiceInfo.FEEDBACK_BRAILLE) != 0 ||
            service.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES != 0
    }

internal fun Configuration.hasHardKeyboard(): Boolean =
    keyboard != Configuration.KEYBOARD_NOKEYS && keyboard != Configuration.KEYBOARD_UNDEFINED &&
        hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO

internal fun AccessibilityManager.zoomControlsNeeded(hardKeyboard: Boolean): Boolean {
    val services = if (isEnabled) getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        .map { EnabledService(it.feedbackType, it.capabilities) } else emptyList()
    return zoomControlsNeeded(isEnabled && isTouchExplorationEnabled, services, hardKeyboard)
}

private val SETTLE = Any()

/** [zoomControlsNeeded] for this device, kept current as services and keyboards come and go. */
@Composable
internal fun rememberZoomControlsNeeded(): Boolean {
    val context = LocalContext.current
    val hardKeyboard = LocalConfiguration.current.hasHardKeyboard()
    val manager = remember(context) { context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager }
    var needed by remember(manager, hardKeyboard) { mutableStateOf(manager.zoomControlsNeeded(hardKeyboard)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(manager, hardKeyboard, lifecycle) {
        val refresh = { needed = manager.zoomControlsNeeded(hardKeyboard) }
        val state = AccessibilityManager.AccessibilityStateChangeListener { refresh() }
        val touch = AccessibilityManager.TouchExplorationStateChangeListener { refresh() }
        // Before API 33 nothing says when a service such as Switch Access starts or stops while another one is already on,
        // but the enabled-services setting changes. The setting is written before the system binds the service, so the
        // manager's list catches up a moment later: look again after a second and after three.
        val main = Handler(Looper.getMainLooper())
        val services = object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) {
                refresh()
                main.removeCallbacksAndMessages(SETTLE)
                HandlerCompat.postDelayed(main, refresh, SETTLE, 1_000)
                HandlerCompat.postDelayed(main, refresh, SETTLE, 3_000)
            }
        }
        val bound = if (Build.VERSION.SDK_INT >= 33) {
            AccessibilityManager.AccessibilityServicesStateChangeListener { refresh() }
                .also { manager.addAccessibilityServicesStateChangeListener(context.mainExecutor, it) }
        } else null
        // Returning from Settings looks again too.
        val resumed = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh() }
        manager.addAccessibilityStateChangeListener(state)
        manager.addTouchExplorationStateChangeListener(touch)
        lifecycle.addObserver(resumed)
        context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, services)
        refresh()
        onDispose {
            manager.removeAccessibilityStateChangeListener(state)
            manager.removeTouchExplorationStateChangeListener(touch)
            context.contentResolver.unregisterContentObserver(services)
            main.removeCallbacksAndMessages(SETTLE)
            if (Build.VERSION.SDK_INT >= 33 && bound != null) manager.removeAccessibilityServicesStateChangeListener(bound)
            lifecycle.removeObserver(resumed)
        }
    }
    return needed
}
