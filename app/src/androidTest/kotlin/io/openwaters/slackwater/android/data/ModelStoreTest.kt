package io.openwaters.slackwater.android.data

import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.prediction.PredictionPurpose
import io.openwaters.slackwater.android.core.prediction.PredictionResult
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.prediction.TimeSpan
import io.openwaters.slackwater.ChsTideFit
import io.openwaters.slackwater.HarmonicConstituent
import io.openwaters.slackwater.iwls.ChsSample
import io.openwaters.slackwater.Station
import java.time.Instant
import java.time.ZoneId
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModelStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val millBay = StationId("chs-mill-bay")

    private fun withStore(block: suspend (ModelStore, File) -> Unit) = runBlocking {
        val directory = File(context.cacheDir, "models-${UUID.randomUUID()}")
        try { block(ModelStore(directory), directory) } finally { directory.deleteRecursively() }
    }

    private fun model(offset: Double, constituents: Int = 1) =
        JSONObject().put("offset", offset).put("constituents", JSONArray(List(constituents) { "C$it" }))

    private fun StoredModel.ready() = (this as? StoredModel.Ready ?: throw AssertionError("expected a model, got $this"))

    @Test fun exactChsRenamePreservesCachedModelsAndRemovalDoesNotRestoreTheLegacyFile() = withStore { previous, directory ->
        val canonical = StationId("chs/07120")
        val legacy = StationId("chs-victoria")
        val other = StationId("chs-unrelated")
        previous.write(legacy, ModelKind.TIDE, model(2.0))
        previous.write(other, ModelKind.TIDE, model(9.0))
        val store = ModelStore(directory, legacyIds = { mapOf(canonical to legacy) })
        assertEquals(setOf(canonical, other), store.storedIds(ModelKind.TIDE))
        val retained = store.read(canonical, ModelKind.TIDE).ready().record
        assertEquals(canonical.value, retained.getString(ModelStore.STATION_FIELD))
        assertEquals(2.0, retained.getDouble("offset"), 0.0)
        assertEquals(legacy.value, previous.read(legacy, ModelKind.TIDE).ready().record.getString(ModelStore.STATION_FIELD))
        store.write(canonical, ModelKind.TIDE, model(3.0))
        assertEquals(3.0, store.read(canonical, ModelKind.TIDE).ready().record.getDouble("offset"), 0.0)
        store.remove(canonical, ModelKind.TIDE)
        assertEquals(StoredModel.Missing, store.read(canonical, ModelKind.TIDE))
        assertEquals(StoredModel.Missing, previous.read(legacy, ModelKind.TIDE))
        assertEquals(setOf(other), store.storedIds(ModelKind.TIDE))

        previous.write(legacy, ModelKind.TIDE, model(4.0))
        val revision = store.revisionFor(canonical).first()
        store.remove(canonical, ModelKind.TIDE)
        assertEquals(revision + 1, store.revisionFor(canonical).first())
    }

    @Test fun stationRevisionOnlyAdvancesForWritesToThatStation() = withStore { store, _ ->
        val revision = store.revisionFor(millBay)
        assertEquals(0L, revision.first())
        store.write(StationId("chs-other"), ModelKind.TIDE, model(2.0))
        assertEquals(0L, revision.first())
        store.write(millBay, ModelKind.TIDE, model(2.0))
        assertEquals(1L, revision.first())
        store.remove(millBay, ModelKind.TIDE)
        assertEquals(2L, revision.first())
    }

    @Test fun legacyTideFitKeepsItsPredictionAndNewFitsUseTheCurrentBasis() = withStore { store, directory ->
        val at = Instant.parse("2026-06-01T00:00:00Z")
        val legacy = JSONObject().put("schemaVersion", 1).put("stationId", millBay.value).put("offset", 0.2)
            .put("constituents", JSONArray().put(JSONObject().put("name", "M3").put("amplitude", 0.8).put("phase", 15.0)))
        directory.mkdirs()
        File(directory, "chs-mill-bay.tide.json").writeText(legacy.toString())
        val expected = Station(listOf(HarmonicConstituent("M3", 0.8, 195.0)), 0.2).heights(at, at).single().heightMetres
        val loaded = store.read(millBay, ModelKind.TIDE).ready().record
        assertEquals(expected, loaded.fittedTide().heights(at, at).single().heightMetres, 1e-9)
        store.write(millBay, ModelKind.TIDE, loaded)
        val rewritten = store.read(millBay, ModelKind.TIDE).ready().record
        assertEquals(2, rewritten.getInt("schemaVersion"))
        assertEquals(expected, rewritten.fittedTide().heights(at, at).single().heightMetres, 1e-9)
        val fresh = JSONObject(legacy.toString()).apply { remove("schemaVersion"); remove("stationId") }
        store.write(millBay, ModelKind.TIDE, fresh)
        val expectedFresh = Station(listOf(HarmonicConstituent("M3", 0.8, 15.0)), 0.2).heights(at, at).single().heightMetres
        assertEquals(expectedFresh, store.read(millBay, ModelKind.TIDE).ready().record.fittedTide().heights(at, at).single().heightMetres, 1e-9)
    }

    @Test fun fullIdsWithSeparatorsRoundTripThroughFileNames() = withStore { store, directory ->
        val ids = listOf(
            StationId("current:noaa/CHB9904"), StationId("noaa/9447130"), StationId("chs-mill-bay"),
            StationId("."), StationId(".."), StationId("a%2Fb"), StationId("café/ø:1"),
        )
        for ((index, id) in ids.withIndex()) store.write(id, ModelKind.CURRENT, model(index.toDouble()))
        assertEquals(ids.toSet(), store.storedIds(ModelKind.CURRENT))
        for ((index, id) in ids.withIndex()) {
            val record = store.read(id, ModelKind.CURRENT).ready().record
            assertEquals(index.toDouble(), record.getDouble("offset"), 0.0)
            assertEquals(id.value, record.getString(ModelStore.STATION_FIELD))
        }
        // Every file is a direct child: no ID escapes the directory or makes a subdirectory.
        assertTrue(directory.listFiles()!!.all { it.isFile })
        assertNull(ModelStore.decodeName("a/b"))
        assertNull(ModelStore.decodeName("%2"))
        assertNull(ModelStore.decodeName("%2f"))
    }

    @Test fun detailCanReadASparseFitWhileLaterWeeksDownload() = withStore { store, _ ->
        val now = Instant.parse("2026-03-02T12:00:00Z")
        val zone = ZoneId.of("America/Vancouver")
        val port = Station(listOf(HarmonicConstituent("M2", 1.0, 15.0)), 2.3)
        val station = StationId("chs/09425")
        val repository = AndroidPredictionRepository(context, store)
        val span = TimeSpan(now, now.plusSeconds(86400))
        suspend fun displayedHeight(): Double {
            val ready = repository.load(station, span, PredictionPurpose.DISPLAY) as PredictionResult.Ready
            return (ready.series as PredictionSeries.Tide).points.first().heightMetres
        }
        val cutoff = now.minusSeconds(21 * 86400L)
        store.fitCanadianTide(station, now, zone, "fit-source") { chunk, grid ->
            if (chunk.end < cutoff) emptyList() else
                port.heights(chunk.start, chunk.end, grid.sampleMinutes * 60.0)
                    .map { ChsSample(it.time.toEpochMilli(), it.heightMetres + 0.5) }
        }
        val widget = repository.load(station, span, PredictionPurpose.WIDGET) as PredictionResult.Ready
        assertEquals("fit-source", widget.fittedIwlsStationId)
        val firstHeight = displayedHeight()
        val firstRevision = store.revision.value
        var checkedDuringRefresh = false
        store.fitCanadianTide(station, now, zone) { chunk, grid ->
            if (!checkedDuringRefresh && chunk.end < cutoff) {
                assertEquals(firstHeight, displayedHeight(), 0.0)
                assertEquals(firstRevision, store.revision.value)
                checkedDuringRefresh = true
            }
            port.heights(chunk.start, chunk.end, grid.sampleMinutes * 60.0)
                .map { ChsSample(it.time.toEpochMilli(), it.heightMetres) }
        }
        assertTrue(checkedDuringRefresh)
        assertTrue(store.revision.value > firstRevision)
        assertEquals(firstHeight - 0.5, displayedHeight(), 0.01)
    }

    @Test fun rejectedTideFitPreservesThePreviousUsableModel() = withStore { store, _ ->
        val start = Instant.parse("2026-01-01T08:00:00Z")
        val end = start.plusSeconds(ChsTideFit.DAYS * 86400L)
        val port = Station(listOf(HarmonicConstituent("M2", 1.0, 15.0)), 2.3)
        store.fitCanadianTide(millBay, end.plusSeconds(12345), ZoneId.of("America/Vancouver")) { chunk, grid ->
            port.heights(chunk.start, chunk.end, grid.sampleMinutes * 60.0)
                .map { ChsSample(it.time.toEpochMilli(), it.heightMetres) }
        }
        val previous = store.read(millBay, ModelKind.TIDE).ready().record
        val next = end.plusSeconds(86400)
        val expected = port.heights(next, next).single().heightMetres
        assertEquals(expected, previous.fittedTide().heights(next, next).single().heightMetres, 0.01)
        val revision = store.revision.value
        try {
            store.fitCanadianTide(millBay, end.plusSeconds(12345), ZoneId.of("America/Vancouver")) { chunk, grid ->
                if (chunk.end < end) throw IOException("Interrupted tide download")
                port.heights(chunk.start, chunk.end, grid.sampleMinutes * 60.0)
                    .map { ChsSample(it.time.toEpochMilli(), it.heightMetres) }
            }
            fail("Expected an interrupted download")
        } catch (_: IOException) {
            val saved = store.read(millBay, ModelKind.TIDE).ready().record
            assertEquals(previous.toString(), saved.toString())
            assertEquals(revision, store.revision.value)
        }
    }

    @Test fun kindsAreSeparateFiles() = withStore { store, _ ->
        store.write(millBay, ModelKind.TIDE_PREVIEW, model(1.0))
        assertEquals(StoredModel.Missing, store.read(millBay, ModelKind.TIDE))
        store.write(millBay, ModelKind.TIDE, model(2.0))
        assertEquals(1.0, store.read(millBay, ModelKind.TIDE_PREVIEW).ready().record.getDouble("offset"), 0.0)
        assertEquals(2.0, store.read(millBay, ModelKind.TIDE).ready().record.getDouble("offset"), 0.0)
        assertEquals(setOf(millBay), store.storedIds(ModelKind.TIDE))
        assertEquals(emptySet<StationId>(), store.storedIds(ModelKind.CURRENT))

        val before = store.revision.value
        store.remove(millBay, ModelKind.TIDE_PREVIEW)
        assertEquals(StoredModel.Missing, store.read(millBay, ModelKind.TIDE_PREVIEW))
        assertTrue(store.read(millBay, ModelKind.TIDE) is StoredModel.Ready)
        assertTrue(store.revision.value > before)
    }

    @Test fun tierChangesInvalidateBeforePurgingOnlyTheOppositeCache() = withStore { legacy, directory ->
        val online = StationId("chs-online")
        val offline = StationId("chs-offline")
        val invalidated = mutableListOf<Pair<StationId, ModelKind>>()
        val tiers = mapOf(online to ModelKind.ONLINE_WINDOW, offline to ModelKind.CURRENT)
        for (id in tiers.keys) {
            legacy.write(id, ModelKind.ONLINE_WINDOW, model(1.0))
            legacy.write(id, ModelKind.CURRENT, model(2.0))
        }
        var fail = true
        val store = ModelStore(directory, currentTier = tiers::get) { id, kind ->
            assertTrue(legacy.read(id, kind) is StoredModel.Ready)
            if (fail) throw IOException("invalidation unavailable")
            invalidated += id to kind
        }
        assertThrows(IOException::class.java) { runBlocking { store.reconcileCurrentTiers() } }
        assertTrue(legacy.read(online, ModelKind.CURRENT) is StoredModel.Ready)
        assertTrue(legacy.read(offline, ModelKind.ONLINE_WINDOW) is StoredModel.Ready)
        assertEquals(StoredModel.Missing, store.read(online, ModelKind.CURRENT))
        assertEquals(setOf(offline), store.storedIds(ModelKind.CURRENT))

        fail = false
        store.reconcileCurrentTiers()
        store.reconcileCurrentTiers()
        assertEquals(listOf(online to ModelKind.CURRENT, offline to ModelKind.ONLINE_WINDOW), invalidated)
        assertEquals(StoredModel.Missing, legacy.read(online, ModelKind.CURRENT))
        assertEquals(StoredModel.Missing, legacy.read(offline, ModelKind.ONLINE_WINDOW))
        assertTrue(legacy.read(online, ModelKind.ONLINE_WINDOW) is StoredModel.Ready)
        assertTrue(legacy.read(offline, ModelKind.CURRENT) is StoredModel.Ready)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { store.update(offline, ModelKind.ONLINE_WINDOW) { model(3.0) } }
        }
        assertEquals(2L, store.revision.value)
    }

    @Test fun tierReplacementCommitsNewCacheBeforeRemovingObsoleteData() = withStore { legacy, directory ->
        legacy.write(millBay, ModelKind.CURRENT, model(1.0))
        val store = ModelStore(directory, currentTier = { ModelKind.ONLINE_WINDOW }) { id, kind ->
            assertEquals(ModelKind.CURRENT, kind)
            assertTrue(legacy.read(id, kind) is StoredModel.Ready)
            assertTrue(legacy.read(id, ModelKind.ONLINE_WINDOW) is StoredModel.Ready)
        }
        store.beforeCommit = { throw IOException("interrupted before rename") }
        assertThrows(IOException::class.java) {
            runBlocking { store.write(millBay, ModelKind.ONLINE_WINDOW, model(2.0)) }
        }
        assertTrue(legacy.read(millBay, ModelKind.CURRENT) is StoredModel.Ready)
        assertEquals(StoredModel.Missing, legacy.read(millBay, ModelKind.ONLINE_WINDOW))
        store.beforeCommit = {}
        store.update(millBay, ModelKind.ONLINE_WINDOW) { model(2.0) }
        assertEquals(StoredModel.Missing, legacy.read(millBay, ModelKind.CURRENT))
        assertTrue(legacy.read(millBay, ModelKind.ONLINE_WINDOW) is StoredModel.Ready)
    }

    @Test fun unknownFieldsSurviveARewrite() = withStore { store, directory ->
        File(directory.apply { mkdirs() }, "chs-mill-bay.tide.json").writeText(
            """{"schemaVersion":1,"stationId":"chs-mill-bay","offset":1.5,"fromANewerBuild":{"kept":[1,2]}}""",
        )
        val stored = store.read(millBay, ModelKind.TIDE).ready()
        assertEquals(1, stored.version)
        store.write(millBay, ModelKind.TIDE, stored.record.put("offset", 2.5))
        val rewritten = store.read(millBay, ModelKind.TIDE).ready().record
        assertEquals(2.5, rewritten.getDouble("offset"), 0.0)
        assertEquals("""{"kept":[1,2]}""", rewritten.getJSONObject("fromANewerBuild").toString())
        // A caller changing the copy it was handed does not change what the next reader sees.
        stored.record.put("offset", 9.0)
        assertEquals(1.5, stored.record.getDouble("offset"), 0.0)
    }

    @Test fun corruptAndUnsupportedFilesReadAsUnavailableAndStayOnDisk() = withStore { store, directory ->
        directory.mkdirs()
        val cases = mapOf(
            "not json" to StoredModel.Unavailable.Reason.CORRUPT,
            """["a list"]""" to StoredModel.Unavailable.Reason.CORRUPT,
            """{"stationId":"chs-mill-bay"}""" to StoredModel.Unavailable.Reason.CORRUPT,
            """{"schemaVersion":"1","stationId":"chs-mill-bay"}""" to StoredModel.Unavailable.Reason.CORRUPT,
            """{"schemaVersion":0,"stationId":"chs-mill-bay"}""" to StoredModel.Unavailable.Reason.UNSUPPORTED_VERSION,
            """{"schemaVersion":3,"stationId":"chs-mill-bay"}""" to StoredModel.Unavailable.Reason.UNSUPPORTED_VERSION,
            """{"schemaVersion":1,"stationId":"chs-fulford-harbour"}""" to StoredModel.Unavailable.Reason.WRONG_STATION,
            """{"schemaVersion":1}""" to StoredModel.Unavailable.Reason.WRONG_STATION,
            """{"schemaVersion":1,"stationId":"chs-mill-bay","samples":[1e309]}""" to StoredModel.Unavailable.Reason.CORRUPT,
        )
        val file = File(directory, "chs-mill-bay.tide.json")
        for ((text, reason) in cases) {
            file.writeText(text)
            assertEquals(text, StoredModel.Unavailable(reason), store.read(millBay, ModelKind.TIDE))
            assertEquals(text, file.readText())
            assertEquals(setOf(millBay), store.storedIds(ModelKind.TIDE))
        }
        // A fresh fit replaces an unreadable file.
        store.write(millBay, ModelKind.TIDE, model(3.0))
        assertEquals(3.0, store.read(millBay, ModelKind.TIDE).ready().record.getDouble("offset"), 0.0)
    }

    @Test fun anEntryThatCannotBeOpenedIsUnavailableNotMissing() = withStore { store, directory ->
        val blocked = File(directory, "chs-mill-bay.current.json").apply { mkdirs(); File(this, "inside").writeText("x") }
        assertEquals(StoredModel.Unavailable(StoredModel.Unavailable.Reason.UNREADABLE), store.read(millBay, ModelKind.CURRENT))
        assertThrows(IOException::class.java) { runBlocking { store.remove(millBay, ModelKind.CURRENT) } }
        assertTrue(blocked.isDirectory)
    }

    @Test fun refusesToRestampAnotherVersionOrStation() = withStore { store, _ ->
        for (record in listOf(
            model(1.0).put(ModelStore.VERSION_FIELD, 3),
            model(1.0).put(ModelStore.VERSION_FIELD, "1"),
            model(1.0).put(ModelStore.STATION_FIELD, "chs-fulford-harbour"),
        )) {
            assertThrows(IllegalArgumentException::class.java) { runBlocking { store.write(millBay, ModelKind.TIDE, record) } }
        }
        assertEquals(StoredModel.Missing, store.read(millBay, ModelKind.TIDE))
    }

    @Test fun interruptedReplacementKeepsThePreviousModel() = withStore { store, directory ->
        store.write(millBay, ModelKind.TIDE, model(1.0))
        store.beforeCommit = { throw IOException("process died") }
        assertThrows(IOException::class.java) { runBlocking { store.write(millBay, ModelKind.TIDE, model(2.0)) } }
        assertEquals(1.0, store.read(millBay, ModelKind.TIDE).ready().record.getDouble("offset"), 0.0)
        assertEquals(listOf("chs-mill-bay.tide.json"), directory.list()!!.toList())

        // A fit cancelled while its record is being written stops before the record replaces the stored one.
        coroutineScope {
            val fit = launch(Dispatchers.IO, start = CoroutineStart.LAZY) { store.write(millBay, ModelKind.TIDE, model(3.0)) }
            store.beforeCommit = { fit.cancel() }
            fit.join()
            assertTrue(fit.isCancelled)
        }
        assertEquals(1.0, store.read(millBay, ModelKind.TIDE).ready().record.getDouble("offset"), 0.0)
        assertEquals(listOf("chs-mill-bay.tide.json"), directory.list()!!.toList())

        // Cancelled once the record is in place: the record stays and observers still hear of it.
        store.beforeCommit = {}
        val before = store.revision.value
        coroutineScope {
            val fit = launch(Dispatchers.IO, start = CoroutineStart.LAZY) { store.write(millBay, ModelKind.TIDE, model(4.0)) }
            store.afterCommit = { fit.cancel() }
            fit.join()
            assertTrue(fit.isCancelled)
        }
        assertEquals(4.0, store.read(millBay, ModelKind.TIDE).ready().record.getDouble("offset"), 0.0)
        assertEquals(before + 1, store.revision.value)
    }

    @Test fun concurrentMergesKeepEveryBlock() = withStore { store, _ ->
        val gate = StationId("current:noaa/CHB9904")
        coroutineScope {
            List(24) { block ->
                async(Dispatchers.IO) {
                    store.update(gate, ModelKind.ONLINE_WINDOW) { stored ->
                        val record = (stored as? StoredModel.Ready)?.record ?: JSONObject().put("blocks", JSONArray())
                        record.apply { getJSONArray("blocks").put(block) }
                    }
                }
            }.awaitAll()
        }
        val blocks = store.read(gate, ModelKind.ONLINE_WINDOW).ready().record.getJSONArray("blocks")
        assertEquals((0 until 24).toSet(), List(blocks.length()) { blocks.getInt(it) }.toSet())
        assertEquals(24L, store.revision.value)

        // Declining to change leaves the record and the revision alone.
        store.update(gate, ModelKind.ONLINE_WINDOW) { null }
        assertEquals(24L, store.revision.value)
        assertEquals(24, store.read(gate, ModelKind.ONLINE_WINDOW).ready().record.getJSONArray("blocks").length())
    }

    @Test fun revisionCountsEveryChangeThatReachedDisk() = withStore { store, _ ->
        coroutineScope {
            List(16) { i ->
                async(Dispatchers.IO) { store.write(StationId("chs-$i"), ModelKind.TIDE, model(i.toDouble())) }
            }.awaitAll()
        }
        assertEquals(16L, store.revision.value)
        store.remove(StationId("chs-absent"), ModelKind.TIDE)
        assertEquals(16L, store.revision.value)
        store.remove(StationId("chs-3"), ModelKind.TIDE)
        assertEquals(17L, store.revision.value)
        val infinite = JSONObject("""{"samples":[1e309]}""")
        assertThrows(IllegalArgumentException::class.java) { runBlocking { store.write(millBay, ModelKind.TIDE, infinite) } }
        assertEquals(17L, store.revision.value)
    }

    @Test fun temporaryFilesFromADeadProcessAreIgnoredThenSwept() = withStore { _, directory ->
        directory.mkdirs()
        File(directory, "chs-mill-bay.tide.json").writeText("""{"schemaVersion":1,"stationId":"chs-mill-bay","offset":1.0}""")
        val leftover = File(directory, ".tmp-${UUID.randomUUID()}").apply { writeText("""{"schemaVersion":1,"stati""") }
        val store = ModelStore(directory)
        assertEquals(setOf(millBay), store.storedIds(ModelKind.TIDE))
        assertEquals(1.0, store.read(millBay, ModelKind.TIDE).ready().record.getDouble("offset"), 0.0)
        store.write(StationId("chs-fulford-harbour"), ModelKind.TIDE, model(2.0))
        assertFalse(leftover.exists())
    }

    @Test fun readersNeverSeeAPartialRecordDuringReplacement() = withStore { store, _ ->
        // Large enough that a write in place would be visible part way through.
        val size = 20_000
        store.write(millBay, ModelKind.TIDE, model(0.0, size))
        coroutineScope {
            val writer = async(Dispatchers.IO) {
                for (i in 1..40) store.write(millBay, ModelKind.TIDE, model(i.toDouble(), size))
            }
            val readers = List(4) {
                async(Dispatchers.IO) {
                    var reads = 0
                    while (!writer.isCompleted || reads == 0) {
                        val record = store.read(millBay, ModelKind.TIDE).ready().record
                        assertEquals(size, record.getJSONArray("constituents").length())
                        reads++
                    }
                }
            }
            (readers + writer).awaitAll()
        }
    }

    @Test fun sharedStoreLivesInTheNoBackupDirectory() {
        val store = ModelStore.get(context)
        assertSame(store, ModelStore.get(context))
        runBlocking {
            val id = StationId("test/${UUID.randomUUID()}")
            store.write(id, ModelKind.TIDE, model(1.0))
            try {
                val file = File(File(context.noBackupFilesDir, "models"), "${ModelStore.encodeName(id.value)}.tide.json")
                assertTrue(file.isFile)
            } finally {
                store.remove(id, ModelKind.TIDE)
            }
        }
    }
}
