package io.openwaters.slackwater.android.detail

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import io.openwaters.slackwater.android.openDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.station.StationResolution
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.data.*
import io.openwaters.slackwater.android.openMenu
import io.openwaters.slackwater.android.stations.StationListModel
import java.io.File
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class DetailConformanceTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val now = Instant.parse("2026-11-06T18:00:00Z")

    @Test fun onlineGateExplanationUsesLocalContextAndPrioritizesNearBarEvidence() {
        val gates = BundledCurrentGates(context.assets)
        val arran = requireNotNull(gates[StationId("chs/08064")])
        val beazley = requireNotNull(gates[StationId("chs/07840")])
        val worst = context.getString(io.openwaters.slackwater.android.R.string.gate_slack_worst,
            "%.1f".format(context.resources.configuration.locales[0], arran.onlineMiss!!.value))
        assertEquals(context.getString(io.openwaters.slackwater.android.R.string.gate_rapids) + " " + worst,
            arran.onlineExplanation(context, SpeedUnit.KNOTS))
        assertTrue(beazley.onlineExplanation(context, SpeedUnit.KNOTS).endsWith(
            context.getString(io.openwaters.slackwater.android.R.string.gate_near_bar)))
    }

    @Test fun mountedStationDateRowOpensTheProductionPicker() {
        val noonAtTheStation = Instant.parse("2026-11-07T20:00:00Z")
        compose.setContent {
            StationDetailScreen(StationListModel.get(context), StationId("noaa/9449880"), now,
                noonAtTheStation, {}, {}, recordVisit = false)
        }
        val chart = hasTestTag("detailTimeline")
        compose.waitUntil(60_000) { compose.onAllNodes(chart).fetchSemanticsNodes().size == 1 }
        compose.openDialog(hasText("Choose a date")) {
            compose.onNode(chart).performScrollTo().performTouchInput { click(Offset(centerX, height - 50.dp.toPx())) }
        }
        compose.onNodeWithText("Choose a date").assertIsDisplayed()
    }

    @Test fun tidePage() = scene("tide", "noaa/9449880")
    @Test fun measuredCurrentPage() = scene("current", "current:noaa/PCT3896")
    @Test fun longStationName() = scene("long-label", "ticon/sunnyvale_east_channel_below_caribbean_drive-sun-usa-cm")
    @Test fun vectorCurrentAtMinimumSpeed() {
        val id = StationId("current:noaa/CHB9904")
        val span = TimeSpan(now, now.plusSeconds(86400))
        val ready = runBlocking { AndroidPredictionRepository(context).load(id, span, PredictionPurpose.DISPLAY) } as PredictionResult.Ready
        val current = ready.series as PredictionSeries.Current
        assertTrue(current.hasCrossAxis)
        val minimum = current.points.minBy { it.magnitudeKnots }
        assertTrue(minimum.magnitudeKnots > 0.0)
        scene("vector-current", id.value, minimum.time)
    }

    @Test fun completedBoundedGateShowsItsBoundWithoutRequestingMoreData() =
        gatePage("chs/08272", "Blackney Passage", 210, 45, provisional = false)

    @Test fun provisionalGateShowsItsBoundAndRequestsMoreData() =
        gatePage("chs/08246", "Johnstone Strait - Central", 60, 35, provisional = true)

    /** Opens Station details once the week has loaded, so the schedule can't push the disclosure from under the tap. */
    private fun openStationDetails() {
        val day = SemanticsMatcher("is a schedule day") {
            it.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.TestTag) { null }?.startsWith("schedule-day-") == true
        }
        compose.waitUntil(60_000) { compose.onAllNodes(day, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Station details").performScrollTo().performClick()
    }

    private fun gatePage(rawId: String, name: String, days: Int, minutes: Int, provisional: Boolean) {
        val store = ModelStore.get(context)
        val id = StationId(rawId)
        val previous = runBlocking { store.read(id, ModelKind.CURRENT) }
        assertTrue(previous is StoredModel.Ready || previous is StoredModel.Missing)
        try {
            val fit = JSONObject("""{"offset":1.387,"constituents":[{"name":"M2","amplitude":1.5,"phase":10}]}""")
                .put("recipe", io.openwaters.slackwater.ChsCurrentFit.STAMP).put("fitDays", days)
                .put("floodDirection", 20).put("ebbDirection", 215)
            runBlocking { store.write(id, ModelKind.CURRENT, fit) }
            compose.setContent { StationDetailScreen(StationListModel.get(context), id, now, null, {}, {}) }
            val bound = context.getString(io.openwaters.slackwater.android.R.string.detail_bound, name, minutes)
            compose.waitUntil(30_000) { compose.onAllNodesWithText(bound).fetchSemanticsNodes().isNotEmpty() }
            val notice = compose.onNodeWithText(context.getString(io.openwaters.slackwater.android.R.string.detail_more_data))
            if (provisional) notice.assertExists() else notice.assertDoesNotExist()
            // The fitted gate's source sentence waits in Station details (#304).
            val source = hasText("These are not CHS-published predictions. Flood direction 20°T.", substring = true)
            compose.onNode(source).assertDoesNotExist()
            openStationDetails()
            compose.onNode(source).performScrollTo().assertIsDisplayed()
        } finally {
            runBlocking {
                if (previous is StoredModel.Ready) store.write(id, ModelKind.CURRENT, previous.record)
                else store.remove(id, ModelKind.CURRENT)
            }
        }
    }

    @Test fun derivedGatePage() {
        val store = ModelStore.get(context)
        val id = StationId("chs/07795")
        val previous = runBlocking { store.read(id, ModelKind.TIDE) }
        assertTrue(previous is StoredModel.Ready || previous is StoredModel.Missing)
        try {
            runBlocking { store.write(id, ModelKind.TIDE, JSONObject("""{"offset":1.387,"constituents":[{"name":"M2","amplitude":1.5,"phase":10}]}""")) }
            scene("derived", "slackwater/1-malibu")
            // The gate's metadata loads apart from the chart, so its context line can arrive after the chart does.
            val note = context.getString(io.openwaters.slackwater.android.R.string.detail_context, "9 kn flood & ebb")
            compose.waitUntil(30_000) { compose.onAllNodesWithText(note).fetchSemanticsNodes().isNotEmpty() }
        } finally {
            runBlocking {
                if (previous is StoredModel.Ready) store.write(id, ModelKind.TIDE, previous.record)
                else store.remove(id, ModelKind.TIDE)
            }
        }
    }

    @Test fun unavailableStationOffersHelpAndNearbyWithoutAStarOrSchedule() {
        val mail = mutableListOf<android.net.Uri>()
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalReportMailer provides ReportMailer { _, uri -> mail += uri; true }) {
                StationDetailScreen(StationListModel.get(context), StationId("ticon/aigio-aig-grc-cmems"), now, null, {}, {})
            }
        }
        compose.waitUntil(30_000) { compose.onAllNodesWithText("Predictions unavailable").fetchSemanticsNodes().isNotEmpty() }
        // Detail §13: "Share station details" asks for a contact or licence, and there is no moment to report.
        compose.onNodeWithText("Share station details").performScrollTo().performClick()
        compose.waitForIdle()
        val (subject, body) = reportFields(mail.single())
        assertEquals(context.getString(io.openwaters.slackwater.android.R.string.detail_report_unavailable), subject)
        assertTrue(body, body.startsWith(context.getString(io.openwaters.slackwater.android.R.string.detail_report_prompt_unavailable) + "\n\n\n"))
        assertFalse(body, body.contains(context.getString(io.openwaters.slackwater.android.R.string.detail_report_moment, "")))
        compose.onNodeWithText("Nearby").assertExists()
        compose.onNodeWithText("Schedule").assertDoesNotExist()
        compose.onNodeWithContentDescription("Add to favorites").assertDoesNotExist()
        compose.onNodeWithTag("detailTimeline").assertDoesNotExist()
    }

    @Test fun neverDownloadedOnlineGateHasAnAlternativeAndNoWeekBar() {
        onlineGatePage(connect = false)
    }

    @Test fun onlineGateFetchesMissingWeekAndDisplaysItWithoutReopening() {
        onlineGatePage(connect = true)
    }

    @Test fun missingWeekWithSavedBlockCanPageBackOffline() {
        onlineGatePage(connect = false, savedWeek = true)
    }

    private fun onlineGatePage(connect: Boolean, savedWeek: Boolean = false) {
        val id = StationId("chs/08064")
        val models = ModelStore.get(context)
        val store = OnlineWindowStore(models)
        val previous = runBlocking { models.read(id, ModelKind.ONLINE_WINDOW) }
        assertTrue(previous is StoredModel.Ready || previous is StoredModel.Missing)
        val network = kotlinx.coroutines.flow.MutableStateFlow(false)
        val catalog = BundledStationCatalog(context.assets)
        val linked = when { savedWeek -> now.plusSeconds(7 * 86400L); connect -> now.plusSeconds(40 * 86400L); else -> null }
        val started = kotlinx.coroutines.CompletableDeferred<Instant>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val downloads = OnlineGateDownloads(
            { (catalog.resolve(it) as? io.openwaters.slackwater.android.core.station.StationResolution.Live)?.identity },
            store::coverage, { station, anchor, today, _ ->
                started.complete(anchor)
                release.await()
                val start = anchor.minusSeconds(48 * 3600L)
                val points = List((48 + 30 * 24) * 4 + 1) { index ->
                    io.openwaters.slackwater.android.data.downloaded(start.plusSeconds(900L * index), kotlin.math.cos(index / 8.0), 40.0, 220.0)
                }
                store.save(station.id, OnlineWindowBlock(points, 40.0, 220.0), today)
                points.last().time
            }, network, kotlinx.coroutines.flow.MutableStateFlow(false), { now },
        )
        val visible = androidx.compose.runtime.mutableStateOf(true)
        val preferred = StationId("chs/08272").takeIf { !connect && !savedWeek }
        val previousFit = preferred?.let { runBlocking { models.read(it, ModelKind.CURRENT) } }
        if (preferred != null) assertTrue(previousFit is StoredModel.Ready || previousFit is StoredModel.Missing)
        var opened: StationId? = null
        try {
            if (preferred != null) {
                val fit = JSONObject("""{"offset":1.387,"constituents":[{"name":"M2","amplitude":1.5,"phase":10}]}""")
                    .put("recipe", io.openwaters.slackwater.ChsCurrentFit.STAMP).put("fitDays", 210)
                    .put("floodDirection", 20).put("ebbDirection", 215)
                runBlocking { models.write(preferred, ModelKind.CURRENT, fit) }
            }
            runBlocking { models.remove(id, ModelKind.ONLINE_WINDOW) }
            if (savedWeek) {
                val zone = java.time.ZoneId.of("America/Vancouver")
                val day = now.atZone(zone).toLocalDate()
                val window = io.openwaters.slackwater.android.core.timeline.TimelineWindow.fixed(day, zone)
                // Stop before next week's midnight so that week really is unavailable.
                val points = List(210 * 4 + 1) { index ->
                    io.openwaters.slackwater.android.data.downloaded(window.start.plusSeconds(900L * index), kotlin.math.cos(index / 8.0), 40.0, 220.0)
                }
                runBlocking { store.save(id, OnlineWindowBlock(points, 40.0, 220.0), now) }
            }
            val mail = mutableListOf<android.net.Uri>()
            compose.setContent {
                androidx.compose.runtime.CompositionLocalProvider(LocalReportMailer provides ReportMailer { _, uri -> mail += uri; true }) {
                    if (visible.value) StationDetailScreen(StationListModel.get(context), id, now, linked, { opened = it }, {}, downloads = downloads)
                }
            }
            compose.waitUntil(60_000) { compose.onAllNodesWithText("instead", substring = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("No saved predictions cover this week.", substring = true).assertExists()
            compose.onNodeWithText("Waiting for signal").assertExists()
            compose.onNodeWithTag("detailTimeline").assertDoesNotExist()
            compose.onNodeWithText("Schedule").assertDoesNotExist()
            // Detail §12.3: the navigation notice and report menu follow the alternative, with no provenance note,
            // and the star still works.
            compose.onNodeWithText("Predictions — not for navigation").assertExists()
            // With no chart on screen the report carries the time it is sent, not a time the timeline kept.
            fun reportCarriesTimeSent() {
                mail.clear()
                val item = compose.openMenu(hasText(context.getString(io.openwaters.slackwater.android.R.string.detail_feedback)),
                    hasText(context.getString(io.openwaters.slackwater.android.R.string.detail_wrong_prediction)))
                val clock24 = android.text.format.DateFormat.is24HourFormat(context)
                val zone = java.time.ZoneId.of("America/Vancouver")
                val before = reportMoment(context.resources, Instant.now(), zone, clock24)
                item.performClick()
                compose.waitForIdle()
                val sent = setOf(before, reportMoment(context.resources, Instant.now(), zone, clock24))
                val (subject, body) = reportFields(mail.single())
                assertEquals(context.getString(io.openwaters.slackwater.android.R.string.detail_wrong_prediction), subject)
                assertTrue(body, body.startsWith(context.getString(io.openwaters.slackwater.android.R.string.detail_report_prompt) + "\n\n\n"))
                val label = context.getString(io.openwaters.slackwater.android.R.string.detail_report_moment, "")
                val moment = body.lines().single { it.startsWith(label) }
                assertTrue("$moment not in $sent", sent.any { moment == label + it })
            }
            reportCarriesTimeSent()
            // The star toggles whatever the stored favorites hold, and is put back as it was.
            val add = hasContentDescription("Add to favorites")
            val remove = hasContentDescription("Remove from favorites")
            val wasFavorite = compose.onAllNodes(remove).fetchSemanticsNodes().isNotEmpty()
            compose.onNode(if (wasFavorite) remove else add).performScrollTo().performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(if (wasFavorite) add else remove).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(if (wasFavorite) add else remove).performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(if (wasFavorite) remove else add).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(context.getString(io.openwaters.slackwater.android.R.string.detail_official), substring = true).assertDoesNotExist()
            compose.onNodeWithText("Publish calendar").assertDoesNotExist()
            compose.onNodeWithText("instead", substring = true).performScrollTo().performClick()
            val alternative = requireNotNull(opened)
            val result = runBlocking { AndroidPredictionRepository(context).load(alternative,
                TimeSpan(now, now.plusSeconds(600)), PredictionPurpose.DISPLAY) } as PredictionResult.Ready
            assertTrue(result.capabilities.continuous)
            if (preferred != null) {
                val target = runBlocking { catalog.resolve(alternative) } as StationResolution.Live
                assertEquals(StationKind.CanadianCurrent, target.identity.kind)
                compose.onNodeWithText("Station details").performScrollTo().performClick()
                compose.onNodeWithTag("online-detail-download-status").assertTextEquals("Not downloaded")
                compose.onNodeWithText("Official CHS predictions downloaded for offline use", substring = true).assertDoesNotExist()
            }
            if (savedWeek) {
                compose.waitUntil(30_000) { compose.onAllNodesWithTag("schedule-week").fetchSemanticsNodes().isNotEmpty() }
                val chooseDate = context.getString(io.openwaters.slackwater.android.R.string.panel_choose_date)
                compose.openDialog(hasText(chooseDate)) { compose.onNodeWithTag("schedule-week").performScrollTo().performClick() }
                compose.onNodeWithText(chooseDate).assertExists()
                compose.onNodeWithText(context.getString(android.R.string.cancel)).performClick()
                compose.onNodeWithContentDescription("Previous week").performClick()
                compose.waitUntil(60_000) { compose.onAllNodesWithTag("detailTimeline").fetchSemanticsNodes().isNotEmpty() }
                assertFalse(started.isCompleted)
                // Back to the uncovered week: the timeline still holds the time chosen on the covered one.
                compose.waitUntil(30_000) { compose.onAllNodesWithContentDescription("Next week").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithContentDescription("Next week").performScrollTo().performClick()
                compose.waitUntil(60_000) { compose.onAllNodesWithText("No saved predictions cover this week.", substring = true).fetchSemanticsNodes().isNotEmpty() }
                // The "instead" card loads again off the main thread and lands above the report button, as on the
                // first visit, so the page waits for it before reporting.
                compose.waitUntil(60_000) { compose.onAllNodesWithText("instead", substring = true).fetchSemanticsNodes().isNotEmpty() }
                reportCarriesTimeSent()
            } else compose.onNodeWithTag("schedule-week").assertDoesNotExist()
            if (connect) {
                network.value = true
                compose.waitUntil(30_000) { started.isCompleted }
                val zone = java.time.ZoneId.of("America/Vancouver")
                assertEquals(requireNotNull(linked).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant(), runBlocking { started.await() })
                compose.waitUntil(30_000) { compose.onAllNodesWithText("Downloading").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Downloads cover about a month and can be refreshed at any time.").assertDoesNotExist()
                compose.onNodeWithText("No saved predictions cover this week.", substring = true).assertDoesNotExist()
                release.complete(Unit)
                compose.waitUntil(60_000) { compose.onAllNodesWithTag("detailTimeline").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Offline available").assertExists()
                compose.onNodeWithText("Waiting for signal").assertDoesNotExist()
            }
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            network.value = false
            release.complete(Unit)
            runBlocking {
                if (previous is StoredModel.Ready) models.write(id, ModelKind.ONLINE_WINDOW, previous.record)
                else models.remove(id, ModelKind.ONLINE_WINDOW)
                if (preferred != null) {
                    if (previousFit is StoredModel.Ready) models.write(preferred, ModelKind.CURRENT, previousFit.record)
                    else models.remove(preferred, ModelKind.CURRENT)
                }
            }
        }
    }

    // Scrubber §17 scenario 25 at the iOS resources pin. Reopen the saved run with a fresh service.
    @Test fun savedOnlineEdgeSurvivesHeldDownloadAndFailedRelaunch() {
        val id = StationId("chs/08064")
        val models = ModelStore.get(context)
        val store = OnlineWindowStore(models)
        val previous = runBlocking { models.read(id, ModelKind.ONLINE_WINDOW) }
        assertTrue(previous is StoredModel.Ready || previous is StoredModel.Missing)
        val catalog = BundledStationCatalog(context.assets)
        val start = now.minusSeconds(3 * 86400)
        val points = List(100 * 4 + 1) { index ->
            io.openwaters.slackwater.android.data.downloaded(start.plusSeconds(900L * index),
                kotlin.math.cos(index / 8.0), 40.0, 220.0)
        }
        val requests = java.util.concurrent.CopyOnWriteArrayList<Instant>()
        fun session(hold: Boolean) = OnlineGateDownloads(
            { (catalog.resolve(it) as? StationResolution.Live)?.identity }, store::coverage, { _, anchor, _, _ ->
                requests.add(anchor)
                if (hold) kotlinx.coroutines.awaitCancellation()
                throw java.io.IOException("Refresh failed")
            }, kotlinx.coroutines.flow.MutableStateFlow(true), kotlinx.coroutines.flow.MutableStateFlow(false),
            { now }, retryDelayMillis = 1)
        val active = androidx.compose.runtime.mutableStateOf<OnlineGateDownloads?>(session(true))
        try {
            runBlocking {
                models.remove(id, ModelKind.ONLINE_WINDOW)
                store.save(id, OnlineWindowBlock(points, 40.0, 220.0), now)
            }
            compose.setContent {
                active.value?.let {
                    StationDetailScreen(StationListModel.get(context), StationId("chs-arran-rapids"), now, points.last().time, {}, {}, downloads = it)
                }
            }
            fun checkEdge(label: Int) {
                val text = context.getString(label)
                val row = hasTestTag("onlineEdgeStatus") and hasText(text)
                compose.waitUntil(30_000) { compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("detailTimeline").assertIsDisplayed()
                compose.onNode(row).performScrollTo().assertIsDisplayed()
                compose.onNodeWithTag("detailPredictionEnd").assertDoesNotExist()
                assertTrue(active.value!!.knownEnds.value.isEmpty())
            }
            checkEdge(io.openwaters.slackwater.android.R.string.gate_downloading)
            compose.runOnIdle { active.value = null }
            compose.waitForIdle()
            compose.runOnIdle { active.value = session(false) }
            checkEdge(io.openwaters.slackwater.android.R.string.gate_failed)
            val count = requests.size
            compose.onNodeWithText(context.getString(io.openwaters.slackwater.android.R.string.gate_retry))
                .performScrollTo().performClick()
            compose.waitUntil(10_000) { requests.size > count }
            val zone = java.time.ZoneId.of("America/Vancouver")
            assertEquals(points.last().time.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant(), requests[count])
        } finally {
            compose.runOnIdle { active.value = null }
            compose.waitForIdle()
            runBlocking {
                if (previous is StoredModel.Ready) models.write(id, ModelKind.ONLINE_WINDOW, previous.record)
                else models.remove(id, ModelKind.ONLINE_WINDOW)
            }
        }
    }

    @Test fun onlineGateEndOfPredictionStopsTheStripAndSaysSo() {
        val id = StationId("chs/08064")
        val zone = java.time.ZoneId.of("America/Vancouver")
        val models = ModelStore.get(context)
        val store = OnlineWindowStore(models)
        val previous = runBlocking { models.read(id, ModelKind.ONLINE_WINDOW) }
        assertTrue(previous is StoredModel.Ready || previous is StoredModel.Missing)
        val catalog = BundledStationCatalog(context.assets)
        // CHS has published two days ahead of now, whatever the fetch asks for.
        val end = now.plusSeconds(2 * 86400L)
        var fetches = 0
        val downloads = OnlineGateDownloads(
            { (catalog.resolve(it) as? StationResolution.Live)?.identity },
            store::coverage, { station, anchor, today, _ ->
                fetches++
                val start = anchor.minusSeconds(48 * 3600L)
                val points = List((java.time.Duration.between(start, end).toMinutes() / 15).toInt() + 1) { index ->
                    io.openwaters.slackwater.android.data.downloaded(start.plusSeconds(900L * index), kotlin.math.cos(index / 8.0), 40.0, 220.0)
                }
                store.save(station.id, OnlineWindowBlock(points, 40.0, 220.0), today)
                points.last().time
            }, kotlinx.coroutines.flow.MutableStateFlow(true), kotlinx.coroutines.flow.MutableStateFlow(false), { now },
            retryDelayMillis = 200,
        )
        val visible = androidx.compose.runtime.mutableStateOf(true)
        try {
            runBlocking { models.remove(id, ModelKind.ONLINE_WINDOW) }
            compose.setContent {
                if (visible.value) StationDetailScreen(StationListModel.get(context), id, now, end.minusSeconds(3600), {}, {},
                    downloads = downloads)
            }
            compose.waitUntil(60_000) { compose.onAllNodesWithTag("detailPredictionEnd").fetchSemanticsNodes().isNotEmpty() }
            // The short block and its retry; the page's daily refresh may add one more once the strip is up.
            assertTrue("$fetches fetches", fetches >= 2)
            assertEquals(end, downloads.knownEnds.value[id])
            val strip = compose.onNodeWithTag("detailTimeline")
            strip.assertIsDisplayed()
            // The notice takes the row under the strip, which on a short phone starts below the first screen.
            compose.onNodeWithTag("detailPredictionEnd").performScrollTo().assertIsDisplayed()
            // The drags and press below land on the strip, so it must still be on screen after that scroll.
            strip.assertIsDisplayed()
            // TalkBack reads the sentence alone: the fog emoji before it is decorative.
            val sentence = context.getString(io.openwaters.slackwater.android.R.string.prediction_end)
            compose.onNodeWithText(sentence).assertIsDisplayed()
            assertEquals(listOf(sentence), compose.onNodeWithTag("detailPredictionEnd").fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsProperties.Text].map { it.text })
            compose.onNodeWithText("Set an alert").assertDoesNotExist()
            compose.onNodeWithText("No saved predictions cover this week.", substring = true).assertDoesNotExist()
            // The saved block serves through the end's own day, so the validity card doesn't call it expired.
            compose.onNodeWithText(context.getString(io.openwaters.slackwater.android.R.string.gate_expired)).assertDoesNotExist()
            // The selection stops at the end: dragging on toward later keeps the notice.
            strip.performTouchInput { swipe(Offset(width * .8f, centerY), Offset(width * .2f, centerY), 300) }
            compose.waitForIdle()
            compose.onNodeWithTag("detailPredictionEnd").assertExists()
            strip.performTouchInput { longClick(center) }
            compose.waitForIdle()
            compose.onNodeWithText("Set alert for", substring = true).assertDoesNotExist()
            strip.performTouchInput { swipe(Offset(width * .2f, centerY), Offset(width * .8f, centerY), 300) }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("detailPredictionEnd").fetchSemanticsNodes().isEmpty() }
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            runBlocking {
                if (previous is StoredModel.Ready) models.write(id, ModelKind.ONLINE_WINDOW, previous.record)
                else models.remove(id, ModelKind.ONLINE_WINDOW)
            }
        }
    }

    @Test fun norwegianStationDetailsNameItsHarmonicPublisher() {
        compose.setContent { StationDetailScreen(StationListModel.get(context), StationId("kartverket/ANX"), now, null, {}, {}) }
        val credit = hasText("Harmonic constants from Kartverket", substring = true)
        openStationDetails()
        compose.waitUntil(60_000) { compose.onAllNodes(credit).fetchSemanticsNodes().isNotEmpty() }
        // Nearby cards can grow while their predictions load above it.
        compose.waitUntil(10_000) { compose.onNode(credit).performScrollTo().isDisplayed() }
    }

    @Test fun waitingPageFillsInWithoutReopeningTheStation() {
        val id = StationId("chs/00382")
        val store = ModelStore.get(context)
        val previous = runBlocking { store.read(id, ModelKind.TIDE) }
        val preview = runBlocking { store.read(id, ModelKind.TIDE_PREVIEW) }
        org.junit.Assume.assumeTrue(previous is StoredModel.Missing && preview is StoredModel.Missing)
        try {
            compose.setContent { StationDetailScreen(StationListModel.get(context), id, now, null, {}, {}) }
            compose.waitUntil(30_000) { compose.onAllNodesWithText("Download for offline use").fetchSemanticsNodes().isNotEmpty() }
            val samples = org.json.JSONArray()
            for (i in -8..8) samples.put(JSONObject().put("time", now.plusSeconds(i * 900L).toString()).put("height", kotlin.math.cos(i / 4.0)))
            runBlocking { store.write(id, ModelKind.TIDE_PREVIEW, JSONObject().put("samples", samples)) }
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("detailTimeline").fetchSemanticsNodes().isNotEmpty() }
            // With no Slackwater activity started the queue does not run, so a requested download waits its turn: the
            // compact notice shows in the alerts area, without the date the preview reaches.
            // An offline or restricted network shows its pause, with the date, instead.
            val paused = TidePreviewDownloads.get(context).networkPause.value
            runBlocking { TidePreviewDownloads.get(context).request(id) }
            val notice = hasAnyAncestor(hasTestTag("chs-download-notice"))
            val line = context.getString(when (paused) {
                null -> io.openwaters.slackwater.android.R.string.tide_download_compact
                io.openwaters.slackwater.android.data.TideDownloadState.DATA_SAVER -> io.openwaters.slackwater.android.R.string.tide_download_restricted
                else -> io.openwaters.slackwater.android.R.string.gate_offline
            })
            compose.waitUntil(30_000) { compose.onAllNodes(hasText(line) and notice).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithTag("chs-download-notice").assertCountEquals(1)
            compose.onNodeWithTag("detailPredictionEnd").assertDoesNotExist()
            // A running download hides the date; a paused one keeps it.
            if (paused == null) compose.onNodeWithText("Predictions available through", substring = true).assertDoesNotExist()
            else compose.onNodeWithText("Predictions available through", substring = true).assertExists()
            compose.onNodeWithText("Set an alert").assertDoesNotExist()
            // The preview fetches the rest on its own, so it offers no download until that download is cancelled.
            compose.onNodeWithText("Download for offline use").assertDoesNotExist()
            // The notice's own Cancel stops it.
            compose.onNode(hasText(context.getString(io.openwaters.slackwater.android.R.string.alert_cancel)) and notice).performScrollTo().performClick()
            compose.waitUntil(30_000) { compose.onAllNodesWithText("Download for offline use").fetchSemanticsNodes().isNotEmpty() }
            // With nothing running, the notice is gone and the date the preview reaches shows instead.
            compose.onNodeWithTag("chs-download-notice").assertDoesNotExist()
            compose.onNodeWithText("Predictions available through", substring = true).assertExists()
            runBlocking { UserStateStore.get(context).downloads.resumeAutomaticDownloads(listOf(id)) }
            compose.waitUntil(30_000) { compose.onAllNodesWithText("Download for offline use").fetchSemanticsNodes().isEmpty() }
            runBlocking { store.write(id, ModelKind.TIDE, JSONObject("""{"offset":1.0,"constituents":[{"name":"M2","amplitude":1.2,"phase":10}]}""")) }
            compose.waitUntil(60_000) { compose.onAllNodesWithText("Set an alert", substring = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Predictions available through", substring = true).assertDoesNotExist()
            compose.onNodeWithTag("chs-download-notice").assertDoesNotExist()
            // A station with predictions keeps no standing download button: Slackwater downloads on its own.
            compose.onNodeWithText("Download for offline use").assertDoesNotExist()
        } finally {
            runBlocking {
                // A failed run must not leave a live download request behind for later tests.
                TidePreviewDownloads.get(context).cancel(id)
                UserStateStore.get(context).downloads.resumeAutomaticDownloads(listOf(id))
                store.remove(id, ModelKind.TIDE); store.remove(id, ModelKind.TIDE_PREVIEW)
            }
        }
    }

    private fun scene(name: String, id: String, at: Instant = now) {
        compose.setContent {
            MaterialTheme { StationDetailScreen(StationListModel.get(context), StationId(id), now, at, {}, {}) }
        }
        val plot = compose.onNodeWithTag("detailTimeline")
        compose.waitUntil(60_000) { compose.onAllNodesWithTag("detailTimeline").fetchSemanticsNodes().size == 1 }
        plot.assertIsDisplayed()
        // A constituent-backed series and a derived gate extend continuously: no end, so no notice (scrubber §12.6).
        compose.onNodeWithTag("detailPredictionEnd").assertDoesNotExist()
        val spoken = plot.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        assertTrue("Missing chart reading on $name", spoken.isNotBlank())
        if (name == "vector-current") assertFalse(spoken, spoken.contains("slack", ignoreCase = true))
        if (name == "derived") assertFalse(spoken, spoken.contains(" kn"))
        if (InstrumentationRegistry.getArguments().getString("screenshots") == "true") {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            compose.waitUntil(60_000) {
                compose.mainClock.advanceTimeBy(64)
                compose.onAllNodesWithTag("detailSkyReady", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithTag("detailCommentary", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            val image = instrumentation.uiAutomation.takeScreenshot()
            val dir = File(context.getExternalFilesDir(null), "detail-evidence").apply { mkdirs() }
            File(dir, "$name-${image.width}x${image.height}.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            image.recycle()
        }
    }
}
