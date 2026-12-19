package io.openwaters.slackwater.android.widgets

import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.ImageView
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

    @Test fun fridayHarborSkyFollowsTheStampedInstantAtBothSizes() = runBlocking {
        val repo = AndroidPredictionRepository(context)
        suspend fun card(time: String, wide: Boolean, show: Boolean = true) =
            rendered(repo, StationId("noaa/9449880"), Instant.parse("2026-07-22T${time}:00Z"),
                ReadingPreferences(showSky = show), wide)
        fun View.image(id: Int) = (findViewById<ImageView>(id).drawable as BitmapDrawable).bitmap
        for (wide in listOf(false, true)) {
            val day = card("00:00", wide)
            val dusk = card("04:30", wide)
            val night = card("08:00", wide)
            val sky = day.image(R.id.widget_sky)
            val x = sky.width / 2
            val blue = Color.blue(sky.getPixel(x, 0))
            if (android.os.Build.VERSION.SDK_INT < 31) assertEquals(0, Color.alpha(sky.getPixel(0, 0)))
            assertEquals(136.0, blue.toDouble(), 2.0)
            assertEquals(65.0, Color.blue(sky.getPixel(x, sky.height - 1)).toDouble(), 2.0)
            assertTrue(Color.blue(dusk.image(R.id.widget_sky).getPixel(x, 0)) in 30 until blue)
            assertEquals(15, Color.blue(night.image(R.id.widget_sky).getPixel(x, 0)))
            val hidden = card("00:00", wide, false)
            assertTrue(sky.sameAs(hidden.image(R.id.widget_sky)))
            if (wide) {
                assertEquals(View.GONE, dusk.findViewById<View>(R.id.widget_sun).visibility)
                assertEquals(View.GONE, night.findViewById<View>(R.id.widget_moon).visibility)
                for (id in listOf(R.id.widget_sun, R.id.widget_moon)) {
                    assertFalse(day.findViewById<View>(id).contentDescription.isNullOrBlank())
                    assertEquals(View.VISIBLE, day.findViewById<View>(id).visibility)
                    assertEquals(View.GONE, hidden.findViewById<View>(id).visibility)
                }
                val moon = day.image(R.id.widget_moon)
                assertTrue(Color.alpha(moon.getPixel(24, 16)) > Color.alpha(moon.getPixel(8, 16)))
            } else {
                assertNull(day.findViewById<View>(R.id.widget_sun))
                assertNull(day.findViewById<View>(R.id.widget_moon))
            }
        }
    }

    @Test fun outsideAlmanacRangeClearsSkyOnReuseAndKeepsTheReading() = runBlocking {
        val repo = object : PredictionRepository {
            override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose) =
                PredictionResult.Unavailable(PredictionResult.Reason.OUTSIDE_COVERAGE)
        }
        val id = StationId("noaa/9449880")
        for (wide in listOf(false, true)) {
            for (time in listOf("1949-12-31T23:59:59.999Z", "2101-01-01T00:00:00Z")) {
                val view = rendered(repo, id, Instant.parse("2026-07-22T00:00:00Z"), wide = wide)
                val stamp = view.findViewById<TextView>(R.id.widget_stamp)
                val before = stamp.text
                val update = renderStationWidget(context, 0, id, WidgetSize(if (wide) 320f else 140f, 160f),
                    1, Instant.parse(time), repo, ReadingPreferences(showSky = wide))
                InstrumentationRegistry.getInstrumentation().runOnMainSync { update.reapply(context, view) }
                assertNotEquals(before, stamp.text)
                assertTrue(view.findViewById<TextView>(R.id.widget_reading).text.isNotBlank())
                assertNull(view.findViewById<ImageView>(R.id.widget_sky).drawable)
                if (wide) for (body in listOf(R.id.widget_sun, R.id.widget_moon)) {
                    assertEquals(View.GONE, view.findViewById<View>(body).visibility)
                    assertNull(view.findViewById<View>(body).contentDescription)
                }
            }
        }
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

    /** Issue #76: with no slack in its span, a derived gate's widget reads the phase and next slack from past it. */
    @Test fun aDerivedGateWithNoSlackInItsSpanReadsItsNeighbours() = runBlocking {
        val now = Instant.parse("2026-07-22T00:00:00Z")
        val id = StationId("slackwater/1-malibu")
        val next = now.plusSeconds(20 * 3600L)
        val repo = object : PredictionRepository {
            override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose) = PredictionResult.Ready(id, span,
                "chs/07795", StationCapabilities.DERIVED_TIMING, PredictionSeries.Derived(emptyList(),
                    PredictionSeries.DerivedSlack(now.minusSeconds(20 * 3600L), io.openwaters.slackwater.ExtremeKind.LOW),
                    PredictionSeries.DerivedSlack(next, io.openwaters.slackwater.ExtremeKind.HIGH)))
        }
        val view = rendered(repo, id, now)
        val reading = view.findViewById<TextView>(R.id.widget_reading).text as Spanned
        assertTrue(reading.toString().startsWith(context.getString(R.string.card_flooding)))
        val ink = reading.getSpans(0, reading.length, ForegroundColorSpan::class.java).single().foregroundColor
        val sky = (view.findViewById<ImageView>(R.id.widget_sky).drawable as BitmapDrawable).bitmap
        for (y in 0 until sky.height) {
            val background = sky.getPixel(sky.width / 2, y)
            assertTrue((Color.luminance(ink) + .05) / (Color.luminance(background) + .05) >= 4.5)
        }
        val caption = view.findViewById<TextView>(R.id.widget_event)
        assertEquals(View.VISIBLE, caption.visibility)
        assertTrue(caption.text.toString(), caption.text.toString().startsWith(context.getString(R.string.card_slack) + " · "))
    }

    /** List §6.2: moving water whose set is unknown reads its full speed and a rotation symbol, with no phase or set. */
    @Test fun aSpeedWithoutADirectionReadsAsRotation() = runBlocking {
        val id = StationId("chs/08064")
        val repo = object : PredictionRepository {
            override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose) = PredictionResult.Ready(id, span,
                "CHS", StationCapabilities.ONLINE_CURRENT, PredictionSeries.Current((-8..96).map {
                    val time = now.plusSeconds(it * 900L)
                    if (it == 0) CurrentPoint(time, 1.0, 2.4, null, magnitudeIsKnown = true) else CurrentPoint(time, 1.0, 1.0, 60.0)
                }, emptyList(), 60.0, 240.0))
        }
        val view = rendered(repo, id).findViewById<TextView>(R.id.widget_reading)
        val speed = formatSpeedValue(2.4, io.openwaters.slackwater.android.core.station.SpeedUnitKind.KNOTS, context.resources.configuration.locales[0])
        assertEquals(context.getString(R.string.card_value_unit, speed, context.getString(R.string.unit_knots)) + " ↻", view.text.toString())
        assertEquals(context.getString(R.string.card_value_unit, speed, context.getString(R.string.spoken_knots)), view.contentDescription)
        // Once the set is known, a render onto the same view clears the spoken speed it no longer matches.
        val known = object : PredictionRepository {
            override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose) = PredictionResult.Ready(id, span,
                "CHS", StationCapabilities.ONLINE_CURRENT, PredictionSeries.Current((-8..96).map {
                    CurrentPoint(now.plusSeconds(it * 900L), 1.0, 1.0, 60.0)
                }, emptyList(), 60.0, 240.0))
        }
        val remote = renderStationWidget(context, 0, id, WidgetSize(320f, 160f), 1, now, known, ReadingPreferences())
        val host = view.rootView
        InstrumentationRegistry.getInstrumentation().runOnMainSync { remote.reapply(context, host) }
        assertNull(host.findViewById<TextView>(R.id.widget_reading).contentDescription)
        // So does a render that resolves no station.
        val spoken = rendered(repo, id).rootView
        val none = renderStationWidget(context, 0, StationId("noaa/withdrawn"), WidgetSize(320f, 160f), 1, now, known, ReadingPreferences())
        InstrumentationRegistry.getInstrumentation().runOnMainSync { none.reapply(context, spoken) }
        assertNull(spoken.findViewById<TextView>(R.id.widget_reading).contentDescription)
    }

    @Test fun provisionalSettingsAndInvalidRecordReachTheLauncherCard() = runBlocking {
        val directory = File(context.cacheDir, "widget-fit-${UUID.randomUUID()}")
        val store = ModelStore(directory)
        val repo = AndroidPredictionRepository(context, store)
        val id = StationId("chs/08246")
        val fit = JSONObject("""{"offset":0.0,"constituents":[{"name":"M2","amplitude":3.0,"phase":10}]}""")
            .put("recipe", ChsCurrentFit.STAMP).put("fitDays", 60).put("floodDirection", 20).put("ebbDirection", 215)
        try {
            store.write(id, ModelKind.CURRENT, fit)
            val prediction = repo.load(id, widgetSpan(now, true), PredictionPurpose.WIDGET) as PredictionResult.Ready
            val slack = (prediction.series as PredictionSeries.Current).events.first { it.kind == CurrentEventKind.SLACK }.time
            val nearSlack = slack.plusSeconds(60)
            val prefs = ReadingPreferences(speedUnit = SpeedUnit.METRES_PER_SECOND, slackWindowKnots = 0.5)
            val card = rendered(repo, id, nearSlack, prefs)
            val reading = card.findViewById<TextView>(R.id.widget_reading).text.toString()
            assertTrue(reading, reading.contains("~") && reading.contains(context.getString(R.string.unit_metres_per_second)))
            // Upcoming approximate speeds keep their orange ink over a solid backing even in daylight.
            val daytime = rendered(repo, id, Instant.parse("2026-07-22T00:00:00Z"), prefs)
            val graph = (daytime.findViewById<ImageView>(R.id.widget_curve).drawable as BitmapDrawable).bitmap
            val pixels = IntArray(graph.width * graph.height)
            graph.getPixels(pixels, 0, graph.width, 0, 0, graph.width, graph.height)
            val backing = 0xff05122a.toInt()
            val orange = 0xffef6f4a.toInt()
            assertTrue(pixels.contains(backing))
            assertTrue(pixels.contains(orange))
            assertTrue((Color.luminance(orange) + .05) / (Color.luminance(backing) + .05) >= 4.5)
            val close = context.getString(R.string.chart_closes)
            assertTrue(card.findViewById<TextView>(R.id.widget_event).text.toString().contains(close))
            val off = rendered(repo, id, nearSlack, prefs.copy(slackWindowKnots = 0.0))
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
        val station = StationId("chs/08246")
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
        val id = StationId("chs/08064")
        try {
            val span = widgetSpan(now, false)
            val samples = generateSequence(span.start.epochSecond - 900) { it + 900 }
                .takeWhile { it <= span.end.epochSecond + 900 }.toList()
            store.write(id, ModelKind.ONLINE_WINDOW, JSONObject()
                .put("times", JSONArray(samples))
                .put("speeds", JSONArray(samples.map { kotlin.math.sin((it - now.epochSecond) / 7200.0) }))
                .put("floodDirection", 20).put("ebbDirection", 215).asDownloaded())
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
        val id = StationId("chs/08064")
        try {
            val yesterday = now.minusSeconds(86400).epochSecond
            store.write(id, ModelKind.ONLINE_WINDOW, JSONObject()
                .put("times", JSONArray(listOf(yesterday, yesterday + 900)))
                .put("speeds", JSONArray(listOf(-1.0, 1.0))).put("floodDirection", 20).put("ebbDirection", 215).asDownloaded())
            val card = rendered(AndroidPredictionRepository(context, store), id)
            assertEquals(context.getString(R.string.card_unavailable), card.findViewById<TextView>(R.id.widget_reading).text)
            assertEquals(View.GONE, card.findViewById<View>(R.id.widget_event).visibility)
            assertEquals(View.GONE, card.findViewById<View>(R.id.widget_curve).visibility)
        } finally { directory.deleteRecursively() }
        Unit
    }
}
