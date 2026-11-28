package io.openwaters.slackwater.android.widgets

import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.ChsCurrentFit
import io.openwaters.slackwater.CurrentEvent
import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.formatSpeedValue
import io.openwaters.slackwater.android.data.*
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WidgetRenderingTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val now = Instant.parse("2026-07-15T12:00:00Z")

    private suspend fun rendered(repo: PredictionRepository, id: StationId, at: Instant = now,
                                prefs: ReadingPreferences = ReadingPreferences(), wide: Boolean = true): View {
        val remote = renderStationWidget(context, 0, id, WidgetSize(if (wide) 320f else 140f, 160f), 1, at, repo, prefs)
        lateinit var view: View
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view = remote.apply(context, FrameLayout(context))
        }
        return view
    }

    /** A current's caption names its next confirmed event of any kind, a maximum or minimum with its speed. */
    @Test fun aCurrentCaptionNamesItsNextEventOfAnyKind() = runBlocking {
        val id = StationId("current:noaa/PCT1391")
        val prefs = ReadingPreferences(speedUnit = SpeedUnit.METRES_PER_SECOND)
        val unit = context.getString(R.string.unit_metres_per_second)
        fun ms(knots: Double) = formatSpeedValue(knots, io.openwaters.slackwater.android.core.station.SpeedUnitKind.METRES_PER_SECOND, context.resources.configuration.locales[0])
        // From now, speed eases to a 0.7 kn lull at +1 h and builds to 2.3 kn at +4 h, every 6 hours, so each event has
        // its turn after it.
        fun repo(events: List<CurrentEvent>, sign: Double = 1.0, capabilities: StationCapabilities = StationCapabilities.HARMONIC_CURRENT,
                 speed: (Double) -> Double = { hours -> 1.5 + 0.8 * kotlin.math.cos(Math.PI * (hours - 4) / 3) }) =
            object : PredictionRepository {
                override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose) = PredictionResult.Ready(id, span,
                    "fixture", capabilities, PredictionSeries.Current((0..96).map {
                        val time = span.start.plusSeconds(it * 1800L)
                        CurrentPoint(time, sign * speed(java.time.Duration.between(now, time).seconds / 3600.0))
                    }, events, 60.0, 240.0))
            }
        fun caption(repo: PredictionRepository) = runBlocking { rendered(repo, id, prefs = prefs) }
            .findViewById<TextView>(R.id.widget_event).text.toString()
        val lull = listOf(CurrentEvent(now.plusSeconds(3600), 0.7, CurrentEventKind.MIN_FLOOD))
        assertTrue(caption(repo(lull)).startsWith(context.getString(R.string.widget_min_flood, ms(0.7), unit) + " · "))
        val ebbLull = listOf(CurrentEvent(now.plusSeconds(3600), -0.7, CurrentEventKind.MIN_EBB))
        assertTrue(caption(repo(ebbLull, -1.0)).startsWith(context.getString(R.string.widget_min_ebb, ms(0.7), unit) + " · "))
        val flood = listOf(CurrentEvent(now.plusSeconds(4 * 3600L), 2.3, CurrentEventKind.MAX_FLOOD))
        assertTrue(caption(repo(flood)).startsWith(context.getString(R.string.widget_max_flood, ms(2.3), unit) + " · "))
        val ebb = listOf(CurrentEvent(now.plusSeconds(4 * 3600L), -2.3, CurrentEventKind.MAX_EBB))
        assertTrue(caption(repo(ebb, -1.0)).startsWith(context.getString(R.string.widget_max_ebb, ms(2.3), unit) + " · "))
        // An approximate model's speed is marked as its reading is.
        val provisional = caption(repo(flood, capabilities = StationCapabilities.PROVISIONAL_CURRENT))
        assertTrue(provisional, provisional.startsWith(context.getString(R.string.widget_max_flood, "~" + ms(2.3), unit) + " · "))
        // A maximum the samples never turn from, as where a downloaded block ends mid-rise, is not named.
        val rising = caption(repo(flood, speed = { hours -> 1.0 + 0.1 * (hours + 24) }))
        assertFalse(rising, rising.contains(context.getString(R.string.widget_max_flood, ms(2.3), unit)))
    }

    @Test fun provisionalSettingsAndInvalidRecordReachTheLauncherCard() = runBlocking {
        val directory = File(context.cacheDir, "widget-fit-${UUID.randomUUID()}")
        val store = ModelStore(directory)
        val repo = AndroidPredictionRepository(context, store)
        val id = StationId("chs-johnstone-strait-central")
        val fit = JSONObject("""{"offset":0.0,"constituents":[{"name":"M2","amplitude":3.0,"phase":10}]}""")
            .put("recipe", ChsCurrentFit.STAMP).put("fitDays", 60).put("floodDirection", 20).put("ebbDirection", 215)
        try {
            store.write(id, ModelKind.CURRENT, fit)
            val prediction = repo.load(id, widgetSpan(now, true), PredictionPurpose.WIDGET) as PredictionResult.Ready
            val slack = (prediction.series as PredictionSeries.Current).events.first { it.kind == CurrentEventKind.SLACK }.time
            val nearSlack = slack.plusSeconds(60)
            val prefs = ReadingPreferences(speedUnit = SpeedUnit.METRES_PER_SECOND, slackWindowKnots = 0.3,
                stationDeltasKn = mapOf(id to 0.2))
            val card = rendered(repo, id, nearSlack, prefs)
            val reading = card.findViewById<TextView>(R.id.widget_reading).text.toString()
            assertTrue(reading, reading.contains("~") && reading.contains(context.getString(R.string.unit_metres_per_second)))
            val close = context.getString(R.string.chart_closes)
            assertTrue(card.findViewById<TextView>(R.id.widget_event).text.toString().contains(close))
            val off = rendered(repo, id, nearSlack, prefs.copy(stationDeltasKn = mapOf(id to -0.3)))
            assertFalse(off.findViewById<TextView>(R.id.widget_event).text.toString().contains(close))
            store.write(id, ModelKind.CURRENT, fit.put("recipe", "obsolete"))
            val invalid = rendered(repo, id)
            assertEquals(context.getString(R.string.card_unavailable), invalid.findViewById<TextView>(R.id.widget_reading).text)
            assertEquals(View.GONE, invalid.findViewById<View>(R.id.widget_curve).visibility)
        } finally { directory.deleteRecursively() }
        Unit
    }

    @Test fun widgetReadsCompleteFitOnBothSidesOfAtomicReplacement() = runBlocking {
        val directory = File(context.cacheDir, "widget-replace-${UUID.randomUUID()}")
        val writer = ModelStore(directory)
        val repo = AndroidPredictionRepository(context, writer)
        val station = StationId("chs-johnstone-strait-central")
        fun fit(amplitude: Double) = JSONObject()
            .put("recipe", ChsCurrentFit.STAMP).put("fitDays", 60).put("offset", 0.0)
            .put("floodDirection", 20).put("ebbDirection", 215)
            .put("constituents", JSONArray().put(JSONObject().put("name", "M2")
                .put("amplitude", amplitude).put("phase", 10)))
        suspend fun reading(): String {
            val card = rendered(repo, station)
            assertEquals(View.VISIBLE, card.findViewById<View>(R.id.widget_curve).visibility)
            return card.findViewById<TextView>(R.id.widget_reading).text.toString()
        }
        val staged = CountDownLatch(1)
        val publish = CountDownLatch(1)
        try {
            writer.write(station, ModelKind.CURRENT, fit(6.0))
            val newReading = reading()
            writer.write(station, ModelKind.CURRENT, fit(1.0))
            val oldReading = reading()
            assertNotEquals(oldReading, newReading)
            writer.beforeCommit = {
                staged.countDown()
                check(publish.await(30, TimeUnit.SECONDS)) { "Widget did not finish reading the staged fit" }
            }
            val replacement = async(Dispatchers.IO) { writer.write(station, ModelKind.CURRENT, fit(6.0)) }
            try {
                assertTrue(staged.await(30, TimeUnit.SECONDS))
                assertEquals(oldReading, reading())
            } finally {
                publish.countDown()
            }
            replacement.await()
            assertEquals(newReading, reading())
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test fun cachedOnlineDataCanCoverTheSmallCardWithoutCoveringTheWideCard() = runBlocking {
        val directory = File(context.cacheDir, "widget-online-${UUID.randomUUID()}")
        val store = ModelStore(directory)
        val repo = AndroidPredictionRepository(context, store)
        val id = StationId("chs-arran-rapids")
        try {
            val span = widgetSpan(now, false)
            val samples = generateSequence(span.start.epochSecond - 900) { it + 900 }
                .takeWhile { it <= span.end.epochSecond + 900 }.toList()
            store.write(id, ModelKind.ONLINE_WINDOW, JSONObject()
                .put("times", JSONArray(samples))
                .put("speeds", JSONArray(samples.map { kotlin.math.sin((it - now.epochSecond) / 7200.0) }))
                .put("floodDirection", 20).put("ebbDirection", 215))
            val covered = rendered(repo, id, wide = false)
            assertEquals(View.VISIBLE, covered.findViewById<View>(R.id.widget_curve).visibility)
            val partial = rendered(repo, id, wide = true)
            assertEquals(context.getString(R.string.card_unavailable), partial.findViewById<TextView>(R.id.widget_reading).text)
            assertEquals(View.GONE, partial.findViewById<View>(R.id.widget_curve).visibility)
        } finally { directory.deleteRecursively() }
        Unit
    }

    @Test fun expiredOnlineCoverageCannotShowAnOldCurveOrClosingTime() = runBlocking {
        val directory = File(context.cacheDir, "widget-expired-${UUID.randomUUID()}")
        val store = ModelStore(directory)
        val id = StationId("chs-arran-rapids")
        try {
            val yesterday = now.minusSeconds(86400).epochSecond
            store.write(id, ModelKind.ONLINE_WINDOW, JSONObject()
                .put("times", JSONArray(listOf(yesterday, yesterday + 900)))
                .put("speeds", JSONArray(listOf(-1.0, 1.0))).put("floodDirection", 20).put("ebbDirection", 215))
            val card = rendered(AndroidPredictionRepository(context, store), id)
            assertEquals(context.getString(R.string.card_unavailable), card.findViewById<TextView>(R.id.widget_reading).text)
            assertEquals(View.GONE, card.findViewById<View>(R.id.widget_event).visibility)
            assertEquals(View.GONE, card.findViewById<View>(R.id.widget_curve).visibility)
        } finally { directory.deleteRecursively() }
        Unit
    }
}
