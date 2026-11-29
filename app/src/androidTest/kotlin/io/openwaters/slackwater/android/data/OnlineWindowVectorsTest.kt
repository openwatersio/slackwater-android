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
import org.json.JSONException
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
        // The unknown sample stores no axis speed, so an older build, which reads speeds as numbers, rejects the block.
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

    @Test fun aVectorDownloadJoinsTheAxisOnlySamplesItOverlaps() = withStore { models, store ->
        store.save(id, OnlineWindowBlock((0..3).map { CurrentPoint(t(it), 1.0) }, 135.0, 315.0), start)
        store.save(id, OnlineWindowBlock((2..5).map { known(it, 2.0, 2.0, 135.0) }, 135.0, 315.0), start)
        // One stored block; the older samples stay axis-only.
        val block = models.blocks().single()
        assertEquals(listOf(CurrentPoint(t(0), 1.0), CurrentPoint(t(1), 1.0)) + (2..5).map { known(it, 2.0, 2.0, 135.0) }, block.points)
        // Only the downloaded vectors are coverage; the older axis-only samples are not (CHS data model §4).
        assertEquals(listOf(TimeSpan(t(2), t(5))), store.coverage(id))
        val raw = (models.read(id, ModelKind.ONLINE_WINDOW) as StoredModel.Ready).record.getJSONArray("blocks").getJSONObject(0)
        assertTrue(raw.getJSONArray("magnitudes").isNull(0))
        assertEquals(1.0, raw.getJSONArray("speeds").getDouble(0), 0.0)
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

    @Test fun axisOnlySamplesFollowAFloodBearingThatTurnedAround() = withStore { models, store ->
        // An older download floods toward 0° at 1 kn; the metadata later names 180° as the flood.
        store.save(id, OnlineWindowBlock((0..1).map { CurrentPoint(t(it), 1.0) }, 0.0, 180.0), start)
        store.save(id, OnlineWindowBlock((2..3).map { known(it, -1.0, 1.0, 0.0) }, 180.0, 0.0), start)
        assertEquals(listOf(-1.0, -1.0, -1.0, -1.0), models.blocks().single().points.map { it.speedKnots })
    }

    @Test fun aMeasuredSpeedWithoutADirectionReplacesAnAxisOnlySample() = withStore { models, store ->
        // As iOS's vector block absorbs the axis-only samples it covers, the new measurement keeps its 1.2 kn.
        store.save(id, OnlineWindowBlock((0..1).map { CurrentPoint(t(it), 0.2) }, 135.0, 315.0), start)
        store.save(id, OnlineWindowBlock(fillUnknownAxis(listOf(unknown(1, 1.2), known(2, 1.0, 1.0, 135.0))), 135.0, 315.0), start)
        val point = models.blocks().single().points[1]
        assertTrue(point.magnitudeIsKnown)
        assertNull(point.directionDegrees)
        assertEquals(1.2, point.magnitudeKnots, 0.0)
    }

    /**
     * CHS data model §4: a download saved before vectors were kept is not coverage, so it is fetched again, and gives no
     * prediction, slack or window; it reads only as an approximate axis speed until a full-vector download covers it.
     */
    @Test fun anAxisOnlyDownloadIsNotCoverageAndReadsOnlyAsAnApproximateAxisSpeed() = withStore { models, store ->
        val repo = AndroidPredictionRepository(context, models)
        store.save(id, OnlineWindowBlock(listOf(CurrentPoint(t(0), 1.0), CurrentPoint(t(1), -1.0), CurrentPoint(t(2), -2.0)), 135.0, 315.0), start)
        assertTrue(store.coverage(id).isEmpty())
        assertEquals(PredictionResult.Unavailable(PredictionResult.Reason.OUTSIDE_COVERAGE),
            repo.load(id, TimeSpan(t(0), t(2)), PredictionPurpose.DISPLAY))
        assertEquals(-1.5, repo.approximateAxisSpeed(id, t(1).plusSeconds(450))!!, 1e-9)
        assertNull(repo.approximateAxisSpeed(id, t(3)))
        // A full-vector download over part of it takes over there; the rest stays approximate.
        store.save(id, OnlineWindowBlock(listOf(known(2, -2.0, 2.0, 315.0), known(3, -1.0, 1.0, 315.0)), 135.0, 315.0), start)
        assertEquals(listOf(TimeSpan(t(2), t(3))), store.coverage(id))
        assertNull(repo.approximateAxisSpeed(id, t(2)))
        assertEquals(1.0, repo.approximateAxisSpeed(id, t(0))!!, 0.0)
        assertTrue(repo.load(id, TimeSpan(t(2), t(3)), PredictionPurpose.DISPLAY) is PredictionResult.Ready)
    }

    /** A measured calm without a direction is a downloaded sample, not one saved before vectors were kept. */
    @Test fun aMeasuredCalmWithoutADirectionIsCoverage() = withStore { models, store ->
        val calm = CurrentPoint(t(1), 0.0, 0.0, null, magnitudeIsKnown = true)
        val block = OnlineWindowBlock(listOf(known(0, 1.0, 1.0, 135.0), calm, known(2, -1.0, 1.0, 315.0)), 135.0, 315.0)
        store.save(id, block, start)
        assertEquals(listOf(block), models.blocks())
        assertEquals(listOf(block.span), store.coverage(id))
        // Stored with its measured magnitude of 0, so it is never mistaken for an older axis-only sample of 0.
        val raw = (models.read(id, ModelKind.ONLINE_WINDOW) as StoredModel.Ready).record.getJSONArray("blocks").getJSONObject(0)
        assertEquals(0.0, raw.getJSONArray("magnitudes").getDouble(1), 0.0)
        assertEquals(0.0, raw.getJSONArray("speeds").getDouble(1), 0.0)
    }

    /** An axis-only sample of exactly 0 inside a block that keeps vectors stays axis-only: its projection is not a slack. */
    @Test fun anAxisOnlyZeroBesideDownloadedVectorsIsNotCoverage() = withStore { models, store ->
        fun array(vararg values: Any?) = org.json.JSONArray(values.map { it ?: org.json.JSONObject.NULL })
        models.write(id, ModelKind.ONLINE_WINDOW, org.json.JSONObject().put("blocks", org.json.JSONArray().put(org.json.JSONObject()
            .put("times", array(t(0).epochSecond, t(1).epochSecond, t(2).epochSecond))
            .put("speeds", array(1.0, 0.0, -1.0)).put("magnitudes", array(1.0, null, 1.0)).put("directions", array(135.0, null, 315.0))
            .put("floodDirection", 135.0).put("ebbDirection", 315.0))))
        assertEquals(listOf(TimeSpan(t(0), t(0)), TimeSpan(t(2), t(2))), store.coverage(id))
        assertEquals(CurrentPoint(t(1), 0.0), models.blocks().single().points[1])
    }

    /** As iOS's axisOnlyOutside: a download replaces the older axis-only samples inside its span, even across a hole. */
    @Test fun aDownloadDropsAxisOnlySamplesInsideItsHoles() = withStore { models, store ->
        store.save(id, OnlineWindowBlock((1..3).map { CurrentPoint(t(it), 1.0) }, 135.0, 315.0), start)
        store.save(id, OnlineWindowBlock(listOf(known(0, 1.0, 1.0, 135.0), known(4, 1.0, 1.0, 135.0)), 135.0, 315.0), start)
        assertEquals(listOf(t(0), t(4)), models.blocks().flatMap { it.points }.map { it.time })
        assertTrue(store.axisOnlyCoverage(id).isEmpty())
    }

    /** An older axis-only sample off the new grid, inside a download's run, is dropped rather than splitting it. */
    @Test fun anOffGridAxisOnlySampleInsideADownloadIsDropped() = withStore { models, store ->
        store.save(id, OnlineWindowBlock(listOf(CurrentPoint(t(0).plusSeconds(450), 1.0)), 135.0, 315.0), start)
        store.save(id, OnlineWindowBlock(listOf(known(0, 1.0, 1.0, 135.0), known(1, 1.0, 1.0, 135.0)), 135.0, 315.0), start)
        assertEquals(listOf(TimeSpan(t(0), t(1))), store.coverage(id))
        assertEquals(listOf(t(0), t(1)), models.blocks().single().points.map { it.time })
    }

    /** A newly measured calm replaces a moving sample at the same time; a moving speed without a direction does not. */
    @Test fun aNewlyMeasuredCalmReplacesAMovingSample() = withStore { models, store ->
        store.save(id, OnlineWindowBlock(listOf(known(0, 2.0, 2.0, 135.0), known(1, 2.0, 2.0, 135.0)), 135.0, 315.0), start)
        val calm = CurrentPoint(t(1), 0.0, 0.0, null, magnitudeIsKnown = true)
        store.save(id, OnlineWindowBlock(listOf(calm), 135.0, 315.0), start)
        assertEquals(calm, models.blocks().single().points[1])
    }
}
