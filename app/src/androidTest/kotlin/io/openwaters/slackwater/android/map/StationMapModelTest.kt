package io.openwaters.slackwater.android.map

import io.openwaters.slackwater.android.data.asDownloaded
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.ChsCurrentFit
import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.android.core.map.MapPinState
import io.openwaters.slackwater.android.core.map.PinBox
import io.openwaters.slackwater.android.data.BundledCurrentRecords
import io.openwaters.slackwater.android.data.subordinateCurrent
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationSeries
import io.openwaters.slackwater.android.data.ModelKind
import io.openwaters.slackwater.android.data.ModelStore
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StationMapModelTest {
    @Test fun frippsInletPinSuppliesBothStationsToTheMapPicker() = runBlocking {
        val model = StationMapModel(InstrumentationRegistry.getInstrumentation().targetContext)
        val box = PinBox(32.3399, -80.4651, 32.3401, -80.4649)
        val at = Instant.parse("2026-06-01T12:00:00Z")
        val tide = StationId("noaa/8668498")
        val current = StationId("current:noaa/ACT7171")
        val choices = setOf(tide, current)
        val pin = model.pins(box, 22.0, null, null, at).single()
        assertEquals(choices, pin.stations.map { it.id }.toSet())
        for (id in choices) {
            val selected = model.pins(box, 22.0, null, id, at).single()
            assertEquals(id, selected.station.id)
            assertEquals(choices, selected.stations.map { it.id }.toSet())
        }
        val filtered = model.pins(box, 22.0, StationSeries.Current, null, at).single()
        assertEquals(listOf(current), filtered.stations.map { it.id })
    }

    /**
     * Current charts §2: a harmonic station's pin reads its full vector. At this instant Bellingham Channel North
     * Entrance runs 2.797 kn along its axis but 3.095 kn in full, setting 5.85°; NOAA publishes 3.058 kn at 6°.
     */
    @Test fun aHarmonicCurrentPinReadsItsFullSpeedAndSet() = runBlocking {
        val model = StationMapModel(InstrumentationRegistry.getInstrumentation().targetContext)
        val box = PinBox(48.59181158447266, -122.65867669677735, 48.593811584472654, -122.65667669677734)
        val pin = model.pins(box, 12.0, StationSeries.Current, null, Instant.parse("2026-06-01T00:00:00Z"))
            .single { it.station.id.value == "current:noaa/PUG1741" }.state
        assertEquals("3.1 kn", pin.reading)
        assertEquals(5.85, requireNotNull(pin.bearing), 0.5)
    }

    /**
     * Current predictions §4: a subordinate's slack is its reference's major-axis crossing moved by the published offset.
     * Chesapeake Bay Entrance still runs across its axis at this crossing, and the pin read 0.4 kn at the predicted slack.
     */
    @Test fun aSubordinateCurrentPinIsSlackAtItsPredictedSlack() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val records = BundledCurrentRecords(context.assets)
        val row = requireNotNull(records["noaa/ACT5176"])
        val station = row.subordinateCurrent(requireNotNull(records.harmonic(row.getString("reference"))))
        val slack = station.events(Instant.parse("2026-07-15T03:40:00Z"), Instant.parse("2026-07-15T04:00:00Z"))
            .single { it.kind == CurrentEventKind.SLACK }.time
        val model = StationMapModel(context)
        val id = StationId("current:noaa/ACT5176")
        val box = PinBox(36.99517, -76.31567, 36.99717, -76.31367)
        suspend fun pin(at: Instant) = model.pins(box, 12.0, StationSeries.Current, id, at).single { it.station.id == id }.state
        assertEquals(MapPinState("#88b868", "0.0 kn", null), pin(slack))
        // Either side the water runs: the flood before the slack, the ebb after it.
        assertEquals(240.0, requireNotNull(pin(slack.minusSeconds(1800)).bearing), 0.0)
        assertEquals(75.0, requireNotNull(pin(slack.plusSeconds(1800)).bearing), 0.0)
    }

    @Test fun bundledReferencesAndSubordinatesKeepTheirReadingsOnWarmRefresh() = runBlocking {
        val model = StationMapModel(InstrumentationRegistry.getInstrumentation().targetContext)
        val at = Instant.parse("2026-12-19T12:00:00Z")
        val bounds = PinBox(0.0, 0.0, 0.01, 0.01)
        val selected = listOf("noaa/9449880", "noaa/TEC4635", "current:noaa/CHB9904", "current:noaa/PCT3896")
        for (rawId in selected) {
            val id = StationId(rawId)
            val pin = model.pins(bounds, 12.0, null, id, at).single { it.station.id == id }
            assertNotNull(rawId, pin.state.reading)
            assertEquals(rawId, pin, model.pins(bounds, 12.0, null, id, at).single { it.station.id == id })
        }
    }

    @Test fun restrictedGaugeHasAnExplanatoryRingAndNeverGetsPredicted() = runBlocking {
        val model = StationMapModel(InstrumentationRegistry.getInstrumentation().targetContext)
        val pins = model.pins(PinBox(38.257, 22.076, 38.258, 22.077), 12.0, StationSeries.Tide, null, Instant.EPOCH)
        val gauge = pins.single { it.station.id == StationId("ticon/aigio-aig-grc-cmems") }
        assertEquals("TICON-4", gauge.station.source)
        assertEquals("unknown", gauge.state.state)
        assertNull(gauge.state.reading)
    }

    @Test fun currentPinStopsShowingItsReadingWhenTheStoredFitLosesItsRecipe() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "map-fit-${UUID.randomUUID()}")
        val store = ModelStore(directory)
        val map = StationMapModel(context, store)
        val id = StationId("chs/08246")
        val bounds = PinBox(50.471, -126.137, 50.472, -126.136)
        val at = Instant.parse("2026-07-15T00:00:00Z")
        suspend fun pin() = map.pins(bounds, 12.0, StationSeries.Current, null, at).single { it.station.id == id }
        val record = JSONObject("""{"offset":2,"fitDays":60,"floodDirection":20,"ebbDirection":215,
            "constituents":[{"name":"M2","amplitude":1,"phase":10}]}""").put("recipe", ChsCurrentFit.STAMP)
        try {
            store.write(id, ModelKind.CURRENT, record)
            assertNotNull(pin().state.reading)
            record.remove("recipe")
            store.write(id, ModelKind.CURRENT, record)
            val unavailable = pin().state
            assertEquals("unknown", unavailable.state)
            assertNull(unavailable.reading)
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test fun doddKeepsItsIdentityWhileOnlyACoveredNonzeroVectorGetsAnArrow() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "map-${UUID.randomUUID()}")
        val store = ModelStore(directory)
        val model = StationMapModel(context, store)
        val bounds = PinBox(49.135, -123.818, 49.136, -123.817)
        val id = StationId("chs/07487")
        val start = Instant.parse("2026-07-15T00:00:00Z")
        suspend fun pin(seconds: Long) = model.pins(bounds, 12.0, StationSeries.Current, null, start.plusSeconds(seconds)).single()
        try {
            val missing = pin(0)
            assertEquals(id, missing.station.id)
            assertEquals("unknown", missing.state.state)
            assertNull(model.currentFields(start).dodd)
            val block = JSONObject().put("times", JSONArray(listOf(start.epochSecond, start.epochSecond + 900)))
                .put("speeds", JSONArray(listOf(1.0, -1.0))).put("floodDirection", 355).put("ebbDirection", 155).asDownloaded()
            store.write(id, ModelKind.ONLINE_WINDOW, block)
            assertEquals(355.0, model.currentFields(start).dodd!!.bearing, 0.0)
            // Halfway, 1 kn toward 355° and 1 kn toward 155° average to about 0.17 kn toward 75°, not slack.
            assertEquals(75.0, model.currentFields(start.plusSeconds(450)).dodd!!.bearing, 0.5)
            val ebb = pin(900)
            assertEquals(155.0, model.currentFields(start.plusSeconds(900)).dodd!!.bearing, 0.0)
            assertEquals(missing.state, ebb.state)
            assertNull(model.currentFields(start.plusSeconds(901)).dodd)
            block.remove("ebbDirection")
            block.remove("floodDirection")
            store.write(id, ModelKind.ONLINE_WINDOW, block)
            assertEquals(missing, pin(0))
            assertNull(model.currentFields(start).dodd)
            assertTrue(model.pins(bounds, 12.0, StationSeries.Tide, null, start).isEmpty())
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }
}
