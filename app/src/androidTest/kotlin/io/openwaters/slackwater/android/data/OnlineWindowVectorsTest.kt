package io.openwaters.slackwater.android.data

import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.core.downloads.fillUnknownAxis
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.StationId
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** CHS data model §4: a saved online window keeps each sample's full speed and direction. */
class OnlineWindowVectorsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val id = StationId("chs-arran-rapids")
    private val start = Instant.parse("2026-08-22T00:00:00Z")
    private fun t(i: Int) = start.plusSeconds(900L * i)
    private fun known(i: Int, axis: Double, speed: Double, direction: Double) = CurrentPoint(t(i), axis, speed, direction)
    private fun unknown(i: Int, speed: Double) = CurrentPoint(t(i), 0.0, speed, null, magnitudeIsKnown = true)

    private fun withStore(body: suspend (ModelStore, OnlineWindowStore) -> Unit) = runBlocking {
        val dir = File(context.cacheDir, "online-vectors-${UUID.randomUUID()}")
        try { body(ModelStore(dir), OnlineWindowStore(ModelStore(dir))) } finally { dir.deleteRecursively() }
    }
    private suspend fun ModelStore.blocks() = OnlineWindowStore.blocks((read(id, ModelKind.ONLINE_WINDOW) as StoredModel.Ready).record)

    @Test fun aVectorBlockWithAnUnknownDirectionRoundTripsAndCannotReadAsCalm() = withStore { models, store ->
        val points = fillUnknownAxis(listOf(known(0, 1.0, 1.2, 150.0), unknown(1, 2.0), known(2, -1.0, 1.1, 300.0)))
        val block = OnlineWindowBlock(points, 135.0, 315.0)
        store.save(id, block, start)
        assertEquals(listOf(block), models.blocks())
        val ready = AndroidPredictionRepository(context, models).load(id, block.span, PredictionPurpose.QUERY) as PredictionResult.Ready
        assertEquals(points, (ready.series as PredictionSeries.Current).points)
        val raw = (models.read(id, ModelKind.ONLINE_WINDOW) as StoredModel.Ready).record.getJSONArray("blocks").getJSONObject(0)
        // The unknown sample stores no axis speed, so nothing can read its estimate as the current.
        assertTrue(raw.getJSONArray("speeds").isNull(1))
        assertTrue(raw.getJSONArray("directions").isNull(1))
        assertThrows(JSONException::class.java) { raw.getJSONArray("speeds").getDouble(1) }
        Unit
    }

    @Test fun aRefreshNeverReplacesAKnownDirectionWithAnUnknownOne() = withStore { models, store ->
        store.save(id, OnlineWindowBlock(listOf(known(0, 1.0, 1.0, 135.0), known(1, 2.0, 2.0, 135.0)), 135.0, 315.0), start)
        store.save(id, OnlineWindowBlock(fillUnknownAxis(listOf(known(0, 1.5, 1.5, 135.0), unknown(1, 2.5))), 135.0, 315.0), start)
        val saved = models.blocks().single().points
        assertEquals(1.5, saved[0].magnitudeKnots, 0.0)
        assertEquals(135.0, saved[1].directionDegrees!!, 0.0)
        assertEquals(2.0, saved[1].magnitudeKnots, 0.0)
    }

    /** A window without vectors, as development builds before CHS data model §4 saved, isn't coverage, and a download replaces it. */
    @Test fun aWindowWithoutVectorsIsFetchedAgain() = withStore { models, store ->
        models.write(id, ModelKind.ONLINE_WINDOW, JSONObject().put("times", JSONArray(listOf(t(0).epochSecond, t(1).epochSecond)))
            .put("speeds", JSONArray(listOf(1.0, 0.0))).put("floodDirection", 135.0).put("ebbDirection", 315.0))
        assertTrue(store.coverage(id).isEmpty())
        val block = OnlineWindowBlock((2..3).map { known(it, 2.0, 2.0, 135.0) }, 135.0, 315.0)
        store.save(id, block, start)
        assertEquals(listOf(block), models.blocks())
    }

    /** A measured calm without a direction stores its magnitude of 0 and is coverage. */
    @Test fun aMeasuredCalmWithoutADirectionIsCoverage() = withStore { models, store ->
        val calm = CurrentPoint(t(1), 0.0, 0.0, null, magnitudeIsKnown = true)
        val block = OnlineWindowBlock(listOf(known(0, 1.0, 1.0, 135.0), calm, known(2, -1.0, 1.0, 315.0)), 135.0, 315.0)
        store.save(id, block, start)
        assertEquals(listOf(block), models.blocks())
        assertEquals(listOf(block.span), store.coverage(id))
        val raw = (models.read(id, ModelKind.ONLINE_WINDOW) as StoredModel.Ready).record.getJSONArray("blocks").getJSONObject(0)
        assertEquals(0.0, raw.getJSONArray("magnitudes").getDouble(1), 0.0)
        assertEquals(0.0, raw.getJSONArray("speeds").getDouble(1), 0.0)
    }

    @Test fun retainedVectorsFollowANewFloodAxis() = withStore { models, store ->
        // The same 2 kn setting 0° is saved under a 0° flood axis, then under a 180° one after the metadata changes.
        store.save(id, OnlineWindowBlock((0..1).map { known(it, 2.0, 2.0, 0.0) }, 0.0, 180.0), start)
        store.save(id, OnlineWindowBlock((2..3).map { known(it, -2.0, 2.0, 0.0) }, 180.0, 0.0), start)
        val block = models.blocks().single()
        assertEquals(180.0, block.floodDirection, 0.0)
        assertEquals(listOf(-2.0, -2.0, -2.0, -2.0), block.points.map { it.speedKnots })
        val series = (BoundedPredictions.current(id, block.span, block.points, 180.0, 0.0) as PredictionResult.Ready).series as PredictionSeries.Current
        assertTrue(series.events.none { it.kind == io.openwaters.slackwater.CurrentEventKind.SLACK })
    }

    /** A sample with no speed or direction can't be stored, so every saved sample is a downloaded one. */
    @Test fun anAxisOnlySampleIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { OnlineWindowBlock(listOf(CurrentPoint(t(0), 1.0)), 135.0, 315.0) }
    }
}
