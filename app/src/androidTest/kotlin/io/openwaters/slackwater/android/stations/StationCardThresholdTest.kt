package io.openwaters.slackwater.android.stations

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.SlackwaterTheme
import io.openwaters.slackwater.android.openFromFooter
import io.openwaters.slackwater.android.data.BundledStationCatalog
import io.openwaters.slackwater.android.data.UserStateStore
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.openwaters.slackwater.android.core.station.LocationFix
import io.openwaters.slackwater.android.core.station.LocationPermission
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.data.ListPreferencesStore
import io.openwaters.slackwater.android.data.ReadingPreferencesStore
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.rules.TemporaryFolder
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class StationCardThresholdTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val files = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun stopStore() = scope.cancel()

    @Test fun mountedCardsRefreshOnResumeAndOnTheNextMinute() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val places = UserStateStore.open(File(files.root, "resume-places.preferences_pb"), BundledStationCatalog(context.assets), scope)
        val prefs = ListPreferencesStore.open(File(files.root, "resume-list.preferences_pb"), scope)
        val location = LocationRepository(object : FixSource {
            override fun permission() = LocationPermission.NOT_GRANTED
            override fun lastKnown() = emptyList<LocationFix>()
            override suspend fun current(): LocationFix? = null
        })
        val readings = ReadingPreferencesStore.open(File(files.root, "resume-reading.preferences_pb"), scope)
        val id = StationId("current:noaa/PUG1527")
        runBlocking {
            prefs.markLocationAsked()
            prefs.markTourSeen()
            places.setFavorite(id, true)
        }
        val model = StationListModel(
            context, listPreferences = prefs, location = location, scope = scope, places = places, readingStore = readings,
        )
        val station = runBlocking {
            withTimeout(30_000) { model.catalog.filterNotNull().first().byId.getValue(id) }
        }
        val owner = object : LifecycleOwner { override val lifecycle = LifecycleRegistry(this) }
        val now = AtomicReference(Instant.parse("2026-06-01T12:00:00Z"))
        val clockReads = AtomicInteger()
        val clock = {
            clockReads.incrementAndGet()
            now.get()
        }
        val key = "favorite-${id.value}"
        val listMatcher = SemanticsMatcher("station list contains the favorite") { node ->
            SemanticsProperties.IndexForKey in node.config && node.config[SemanticsProperties.IndexForKey](key) >= 0
        }
        val cardMatcher = hasAnyAncestor(listMatcher) and
            hasContentDescription(station.name, substring = true) and
            hasContentDescription(context.getString(R.string.spoken_knots), substring = true, ignoreCase = true)
        val list = compose.onNode(listMatcher)
        val card = compose.onNode(cardMatcher)
        val timeline = compose.onNodeWithTag("detailTimeline")
        fun reading() = card.fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        fun selection() = timeline.fetchSemanticsNode().config[SemanticsProperties.StateDescription]

        compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        try {
            compose.setContent {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = LocalDensity.current
                    val wide = with(density) { Density(minOf(maxWidth.toPx() / 720f, maxHeight.toPx() / 500f), fontScale) }
                    CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalDensity provides wide) {
                        SlackwaterTheme { StationsHome(onDownloads = {}, model = model, clock = clock) }
                    }
                }
            }
            compose.waitUntil(30_000) { compose.onAllNodes(cardMatcher).fetchSemanticsNodes().isNotEmpty() }
            val initialTop = card.fetchSemanticsNode().boundsInRoot.top
            list.performScrollToKey(key)
            val scrolled = card.fetchSemanticsNode()
            assertTrue("The favorite must move before the resume check", scrolled.boundsInRoot.top < initialTop)
            card.performClick()
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("detailTimeline").fetchSemanticsNodes().isNotEmpty() }
            val home = selection()
            val later = timeline.fetchSemanticsNode().config[SemanticsActions.CustomActions]
                .single { it.label == context.getString(R.string.alert_plot_later) }
            compose.runOnIdle { assertTrue(later.action()) }
            val selected = selection()
            assertTrue("The detail must select a time away from now", selected != home)
            val before = reading()

            compose.mainClock.autoAdvance = false
            compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.CREATED }
            compose.mainClock.advanceTimeByFrame()
            val callsWhilePaused = clockReads.get()
            now.set(Instant.parse("2026-06-02T18:00:00Z"))
            compose.mainClock.advanceTimeBy(60_000)
            assertEquals(callsWhilePaused, clockReads.get())
            assertEquals(before, reading())

            compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            compose.mainClock.advanceTimeByFrame()
            val resumedAt = compose.mainClock.currentTime
            assertEquals(callsWhilePaused + 1, clockReads.get())
            compose.waitUntil(30_000) {
                compose.mainClock.advanceTimeByFrame()
                reading() != before
            }
            val afterResume = reading()
            assertEquals(selected, selection())
            val resumed = card.fetchSemanticsNode()
            assertEquals(scrolled.id, resumed.id)
            assertEquals(scrolled.boundsInRoot.top, resumed.boundsInRoot.top, 1f)

            now.set(now.get().plusSeconds(60))
            compose.mainClock.advanceTimeBy(resumedAt + 59_000 - compose.mainClock.currentTime)
            assertEquals(callsWhilePaused + 1, clockReads.get())
            assertEquals(afterResume, reading())
            compose.mainClock.advanceTimeBy(1_050)
            assertEquals(callsWhilePaused + 2, clockReads.get())
            compose.waitUntil(30_000) {
                compose.mainClock.advanceTimeByFrame()
                reading() != afterResume
            }
        } finally {
            compose.mainClock.autoAdvance = true
            compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.DESTROYED }
        }
    }

    @Test fun mountedCurrentCardRedrawsItsSlackWindowBeforeTheNextTick() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = StationListModel.get(context)
        val id = StationId("current:noaa/PUG1527")
        val station = runBlocking { withTimeout(30_000) { model.catalog.filterNotNull().first().byId.getValue(id) } }
        val now = Instant.parse("2026-06-01T12:00:00Z")
        val store = ReadingPreferencesStore.open(File(files.root, "reading.preferences_pb"), scope)
        runBlocking { store.setSlackWindowKnots(0.0) }
        val loaded = AtomicReference<Double>()
        compose.setContent {
            val prefs = store.preferences.collectAsState(initial = null).value?.getOrThrow()
            if (prefs != null) SlackwaterTheme {
                StationCard(station, null, now, prefs, { at, threshold ->
                    model.card(id, at, threshold).also { data ->
                        checkNotNull(data.curve) { "Missing Tacoma Narrows curve at $at" }
                        loaded.set(threshold)
                    }
                }, onOpen = null)
            }
        }

        val card = compose.onNodeWithContentDescription(station.name, substring = true)
        fun bluePixels(threshold: Double): Int {
            compose.waitUntil(30_000) { loaded.get() == threshold }
            compose.waitForIdle()
            return card.blueWindowPixels()
        }

        val off = bluePixels(0.0)
        runBlocking { store.setSlackWindowKnots(0.5) }
        val narrow = bluePixels(0.5)
        assertTrue("Enabling the threshold should draw a blue slack window", narrow > off)
        runBlocking { store.setSlackWindowKnots(1.0) }
        assertTrue("Increasing the threshold should widen the blue window", bluePixels(1.0) > narrow)
        runBlocking { store.setSlackWindowKnots(0.0) }
        assertEquals(off, bluePixels(0.0))
    }
    private fun SemanticsNodeInteraction.blueWindowPixels(): Int {
        val pixels = captureToImage().toPixelMap()
        return (0 until pixels.height).sumOf { y ->
            (0 until pixels.width).count { x ->
                val color = pixels[x, y]
                color.blue > color.red + 0.4f && color.green > color.red + 0.3f
            }
        }
    }

    @Test fun listCardReflectsComfortCurrentChangedThroughSettings() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = StationId("current:noaa/PUG1527")
        val places = UserStateStore.open(File(files.root, "places.preferences_pb"), BundledStationCatalog(context.assets), scope)
        val store = ReadingPreferencesStore.open(File(files.root, "reading.preferences_pb"), scope)
        runBlocking { store.setSlackWindowKnots(0.0) }
        val model = StationListModel(context, scope = scope, places = places, readingStore = store)
        val fixed = Instant.parse("2026-06-01T12:00:00Z")
        val station = runBlocking {
            withTimeout(10_000) { model.readingPreferences.first { it.slackWindowKnots == 0.0 } }
            places.recordVisit(id)
            // With no location fix, Boston anchors Near Me and Tacoma stays in Recents.
            places.recordVisit(StationId("noaa/8443970"))
            withTimeout(30_000) { model.catalog.filterNotNull().first().byId.getValue(id) }
        }
        val settings = context.getString(R.string.settings_title)
        val card = compose.onNodeWithContentDescription(station.name, substring = true)

        compose.setContent {
            SlackwaterTheme {
                Box(Modifier.widthIn(max = 390.dp)) {
                    StationsHome(onDownloads = {}, model = model, clock = { fixed })
                }
            }
        }
        val list = compose.onNode(hasScrollAction())
        compose.waitUntil("List includes the Settings footer", 60_000) {
            compose.onAllNodes(hasScrollAction()).fetchSemanticsNodes().any { node ->
                SemanticsProperties.IndexForKey in node.config && node.config[SemanticsProperties.IndexForKey]("footer") >= 0
            }
        }
        val unit = context.getString(R.string.spoken_knots)
        val loadedCard = hasContentDescription(station.name, substring = true) and
            hasContentDescription(unit, substring = true, ignoreCase = true)
        compose.waitUntil("Settings and the loaded Tacoma card are both visible", 30_000) {
            list.performScrollToKey("footer")
            compose.onAllNodes(hasText(settings) and hasClickAction()).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodes(loadedCard).fetchSemanticsNodes().isNotEmpty()
        }
        val mounted = card.fetchSemanticsNode().id
        // A capture holds only the card's visible part, and the footer's scroll leaves a different part of it on a short
        // screen each time, so every count first brings the whole card into view.
        fun cardPixels() = card.performScrollTo().blueWindowPixels()
        val off = cardPixels()
        fun changeThreshold(increase: Boolean) {
            val label = context.getString(if (increase) R.string.settings_increase else R.string.settings_decrease)
            compose.openFromFooter("footerSettings", hasContentDescription(label))
            val button = compose.onNodeWithContentDescription(label)
            button.performScrollTo()
            for (step in 1..5) {
                button.performClick()
                val target = (if (increase) step else 5 - step) / 10.0
                compose.waitUntil("Comfort current reaches $target kn", 10_000) {
                    model.readingPreferences.value.slackWindowKnots == target
                }
            }
            compose.onNodeWithText(context.getString(R.string.close)).performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
            assertEquals(mounted, card.fetchSemanticsNode().id)
        }
        changeThreshold(true)
        compose.waitUntil(30_000) { cardPixels() > off }
        changeThreshold(false)
        compose.waitUntil(30_000) { cardPixels() == off }
    }
}
