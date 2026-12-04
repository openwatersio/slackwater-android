package io.openwaters.slackwater.android.data

import io.openwaters.slackwater.HarmonicConstituent
import io.openwaters.slackwater.HarmonicFit
import io.openwaters.slackwater.android.core.downloads.CanadianCurrentModel
import io.openwaters.slackwater.android.core.prediction.PredictionPurpose
import io.openwaters.slackwater.android.core.prediction.PredictionResult
import io.openwaters.slackwater.android.core.prediction.StationCapabilities
import io.openwaters.slackwater.android.core.prediction.TimeSpan
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.TidePoint
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.iwls.IwlsException
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import org.junit.Assert.*
import org.junit.Test

class TidePreviewDownloadsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val station = StationId("chs-point-atkinson")
    private val now = Instant.parse("2026-11-07T00:00:00Z")
    private val points = listOf(TidePoint(now, 2.0), TidePoint(now.plusSeconds(300), 2.5))

    @Test fun visibleDownloadStateGoesOfflineBeforeTheTransferStops() = withQueue { worker, catalog, store, models ->
        val network = MutableStateFlow<TideDownloadState?>(null)
        val release = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val queue = TidePreviewDownloads(worker, store, models, catalog, network,
            AndroidPredictionRepository(context, models), fit = { _, _, _ -> }) { _, _ ->
            withContext(NonCancellable) {
                entered.complete(Unit)
                release.await()
            }
            points
        }
        try {
            queue.activityStarted()
            queue.request(station)
            entered.await()
            assertEquals(TideDownloadState.DOWNLOADING, queue.stationState(station).first())
            network.value = TideDownloadState.WAITING_FOR_NETWORK
            assertEquals(TideDownloadState.WAITING_FOR_NETWORK, queue.stationState(station).first())
            assertEquals(TideDownloadState.DOWNLOADING, queue.states.value[station])
        } finally {
            release.complete(Unit)
        }
    }

    @Test fun transientIntentReadErrorDoesNotEndQueueObservation() = withQueue { worker, catalog, _, models ->
        val reads = AtomicInteger()
        val store = DownloadIntentStore(readOnlyData {
            if (reads.incrementAndGet() in setOf(1, 3)) throw java.io.IOException("temporary read error")
            preferencesOf(stringSetPreferencesKey("previewRequested") to setOf(station.value))
        }, catalog)
        val queue = TidePreviewDownloads(worker, store, models, catalog,
            MutableStateFlow(TideDownloadState.WAITING_FOR_NETWORK), AndroidPredictionRepository(context, models), fit = { _, _, _ -> }) { _, _ ->
            error("offline request must not fetch")
        }
        queue.activityStarted()
        queue.states.first { it[station] == TideDownloadState.WAITING_FOR_NETWORK }
        assertTrue(reads.get() >= 4)
    }

    @Test fun cancellingAReferenceClearsTheQueuedStateOfItsDerivedGate() = withQueue { worker, catalog, store, models ->
        val gate = StationId("chs-malibu-rapids")
        val other = StationId("chs-abbotts-harbour")
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models),
            referencePortIds = { setOf(station) }, gateReferences = { mapOf(gate to station) },
            fit = { _, _, _ -> error("The first preview is still downloading") }) { port, _ ->
            assertEquals(other, port.id)
            awaitCancellation()
        }
        queue.activityStarted()
        worker.launch { queue.fitWhileStarted(MutableStateFlow(listOf(other, gate))) }
        queue.states.first { it[other] == TideDownloadState.DOWNLOADING }
        assertEquals(TideDownloadState.QUEUED, queue.stationState(gate).first())
        queue.cancel(station)
        assertNull(queue.stationState(gate).first())
        assertNull(queue.stationState(station).first())
    }

    @Test fun incompatibleIntentCompletesWithOneError() = runBlocking {
        val reads = AtomicInteger()
        val store = DownloadIntentStore(readOnlyData {
            reads.incrementAndGet()
            preferencesOf(intPreferencesKey("version") to 99)
        }, BundledStationCatalog(context.assets))
        val observations = withTimeout(5_000) { store.state.toList() }
        assertTrue(observations.single().exceptionOrNull() is java.io.IOException)
        assertEquals(1, reads.get())
    }

    private fun readOnlyData(read: () -> Preferences) = object : DataStore<Preferences> {
        override val data = flow { emit(read()) }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            error("unexpected write")
    }

    private fun withQueue(block: suspend (
        CoroutineScope, BundledStationCatalog, DownloadIntentStore, ModelStore,
    ) -> Unit) = runBlocking {
        withTimeout(15_000) {
            val directory = File(context.cacheDir, "queue-${UUID.randomUUID()}").apply { mkdirs() }
            val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val catalog = BundledStationCatalog(context.assets)
                val store = DownloadIntentStore.open(File(directory, "requests.preferences_pb"), catalog, worker)
                val models = ModelStore(File(directory, "models"))
                block(worker, catalog, store, models)
            } finally {
                worker.coroutineContext.job.cancelAndJoin()
                directory.deleteRecursively()
            }
        }
        Unit
    }

    @Test fun restoredCurrentRequestPublishesProvisionalThenFinalWithoutDowngrading() = withQueue { worker, catalog, store, models ->
        val id = StationId("chs-johnstone-strait-central")
        val gate = requireNotNull(BundledCurrentGates(context.assets)[id])
        val repository = AndroidPredictionRepository(context, models)
        val early = CanadianCurrentModel(id, 60.0, 30.0, 210.0,
            HarmonicFit(listOf(HarmonicConstituent("M2", 2.0, 25.0)), 0.2, 0.0, emptyList()))
        val provisionalReady = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        store.requestDownloads(listOf(id, station))
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null), repository,
            currentGate = { it == id }, fit = { gateStation, _, _ ->
                assertEquals(id, gateStation.id)
                models.publishCurrentFit(gate, early)
                provisionalReady.complete(Unit)
                finish.await()
                models.publishCurrentFit(gate, early.copy(fitDays = 210.0))
            }) { _, _ -> error("Current gate requested a tide preview") }
        queue.activityStarted()
        provisionalReady.await()
        suspend fun capability() = (repository.load(id, TimeSpan(now, now.plusSeconds(3600)),
            PredictionPurpose.DISPLAY) as PredictionResult.Ready).capabilities
        assertEquals(StationCapabilities.PROVISIONAL_CURRENT, capability())
        finish.complete(Unit)
        store.state.first { id !in it.getOrThrow().requested }
        val revision = models.revision.value
        models.publishCurrentFit(gate, early)
        assertEquals(revision, models.revision.value)
        assertEquals(gate.compatibleFit(id.value, early.recipe, 210.0)?.capability, capability())
        assertTrue(station in store.state.first().getOrThrow().requested)
    }

    @Test fun restoredGateReferenceFitsWithoutAPreviewAndUnlocksGateDetail() = withQueue { worker, catalog, store, models ->
        val gate = StationId("chs-malibu-rapids")
        val references = derivedGatesByReference(context.assets)
        assertTrue(gate in references.getValue(station))
        store.requestDownloads(listOf(station))
        val repository = AndroidPredictionRepository(context, models)
        val network = MutableStateFlow<TideDownloadState?>(TideDownloadState.DATA_SAVER)
        val calls = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, network, repository,
            gateReferences = { mapOf(gate to station) }, referencePortIds = { references.keys }, fit = { port, _, _ ->
                assertEquals(station, port.id)
                calls.incrementAndGet()
                models.write(station, ModelKind.TIDE, org.json.JSONObject(
                    """{"offset":2.0,"constituents":[{"name":"M2","amplitude":1.0,"phase":15}]}"""))
            }) { _, _ -> error("A derived gate requires a full reference fit") }
        queue.activityStarted()
        queue.states.first { it[station] == TideDownloadState.DATA_SAVER }
        assertEquals(TideDownloadState.DATA_SAVER, queue.stationState(gate).first())
        assertEquals(0, calls.get())
        network.value = null
        store.state.first { station !in it.getOrThrow().requested }
        val result = repository.load(gate, TimeSpan(now, now.plusSeconds(86400)), PredictionPurpose.DISPLAY)
        assertEquals(StationCapabilities.DERIVED_TIMING, (result as PredictionResult.Ready).capabilities)
        network.value = TideDownloadState.WAITING_FOR_NETWORK
        store.requestDownloads(listOf(station))
        store.state.first { station !in it.getOrThrow().requested }
        assertEquals(1, calls.get())
    }

    @Test fun directPreviewFailureLeavesTheDerivedGateFitRunnable() = withQueue { worker, catalog, store, models ->
        val fetching = CompletableDeferred<Unit>()
        val failPreview = CompletableDeferred<Unit>()
        val fitStarted = CompletableDeferred<Unit>()
        val finishFit = CompletableDeferred<Unit>()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), referencePortIds = { setOf(station) },
            fit = { _, _, _ -> fitStarted.complete(Unit); finishFit.await() }) { _, _ ->
            fetching.complete(Unit)
            failPreview.await()
            throw IwlsException.Permanent("Incomplete tide preview")
        }
        queue.activityStarted()
        queue.request(station)
        fetching.await()
        store.requestDownloads(listOf(station))
        failPreview.complete(Unit)
        fitStarted.await()
        val pending = store.state.first().getOrThrow()
        assertTrue(station in pending.requested)
        assertFalse(station in pending.previewRequested)
        finishFit.complete(Unit)
        store.state.first { station !in it.getOrThrow().requested }
    }

    @Test fun directRequestDuringReferenceFitPublishesPreviewBeforeManualFit() = withQueue { worker, catalog, store, models ->
        val referenceStarted = CompletableDeferred<Unit>()
        val referenceCancelled = CompletableDeferred<Unit>()
        val manualStarted = CompletableDeferred<Unit>()
        val finishManual = CompletableDeferred<Unit>()
        store.requestDownloads(listOf(station))
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), referencePortIds = { setOf(station) },
            fit = { _, _, manual ->
                if (!manual) {
                    referenceStarted.complete(Unit)
                    try { awaitCancellation() } finally { referenceCancelled.complete(Unit) }
                }
                manualStarted.complete(Unit)
                finishManual.await()
            }) { _, at -> listOf(TidePoint(at.minusSeconds(300), 1.0), TidePoint(at.plusSeconds(300), 2.0)) }
        queue.activityStarted()
        referenceStarted.await()
        queue.request(station)
        manualStarted.await()
        assertTrue(referenceCancelled.isCompleted)
        assertTrue(models.read(station, ModelKind.TIDE_PREVIEW) is StoredModel.Ready)
        val pending = store.state.first().getOrThrow()
        assertTrue(station in pending.requested && station in pending.tideFitRequested)
        finishManual.complete(Unit)
        store.state.first { it.getOrThrow().let { state -> station !in state.requested && station !in state.previewRequested } }
    }

    @Test fun managerCancellationClearsBothRequestsForAReferencePort() = withQueue { worker, catalog, store, models ->
        val queue = TidePreviewDownloads(worker, store, models, catalog,
            MutableStateFlow(TideDownloadState.DATA_SAVER), AndroidPredictionRepository(context, models),
            referencePortIds = { setOf(station) }, fit = { _, _, _ -> error("Unexpected fit") }) { _, _ -> error("Unexpected preview") }
        queue.activityStarted()
        for (referenceFirst in listOf(false, true)) {
            if (referenceFirst) {
                store.requestDownloads(listOf(station))
                queue.states.first { it[station] == TideDownloadState.DATA_SAVER }
            }
            queue.request(station)
            if (!referenceFirst) store.requestDownloads(listOf(station))
            queue.cancelFromManager(station)
            val intent = store.state.first().getOrThrow()
            assertFalse(station in intent.requested || station in intent.previewRequested || station in intent.tideFitRequested)
            assertNull(queue.states.value[station])
        }
    }

    @Test fun automaticFitResumesOnNetworkRecoveryWhileDeferred() = withQueue { worker, catalog, store, models ->
        val recovery = MutableStateFlow(0L)
        val calls = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), recovery, fit = { _, _, _ -> }) { _, _ ->
            if (calls.incrementAndGet() == 1) throw IwlsException.Transient("No route")
            points
        }
        queue.activityStarted()
        val automatic = worker.launch { queue.fitWhileStarted(MutableStateFlow(listOf(station))) }
        withTimeout(10_000) {
            queue.states.first { it[station] == TideDownloadState.WAITING_TO_RETRY }
            recovery.value++
            while (models.read(station, ModelKind.TIDE_PREVIEW) !is StoredModel.Ready) delay(10)
        }
        assertEquals(2, calls.get())
        automatic.cancelAndJoin()
    }

    @Test fun cancellingDeferredDownloadSuppressesReconnectUntilExplicitRetry() = withQueue { worker, catalog, store, models ->
        val recovery = MutableStateFlow(0L)
        val calls = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), recovery, fit = { _, _, _ -> }) { _, _ ->
            if (calls.incrementAndGet() == 1) throw IwlsException.Transient("No route")
            points
        }
        queue.activityStarted()
        val automatic = worker.launch { queue.fitWhileStarted(MutableStateFlow(listOf(station))) }
        withTimeout(10_000) {
            queue.states.first { it[station] == TideDownloadState.WAITING_TO_RETRY }
            queue.cancelFromManager(station)
            assertFalse(queue.states.value.containsKey(station))
            assertTrue(station in store.state.first().getOrThrow().cancelled)
            recovery.value++
            // The reconnect wakes the loop at once; give it time to refetch if the cancellation were ignored.
            delay(1_000)
            assertEquals(1, calls.get())
            assertTrue(automatic.isActive)
            queue.retry(station)
            store.state.first { station !in it.getOrThrow().previewRequested }
        }
        automatic.cancelAndJoin()
        assertEquals(2, calls.get())
    }

    @Test fun deferralClearsWhenTheLoopStopsAndReturnsWithoutRefetching() = withQueue { worker, catalog, store, models ->
        val calls = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), fit = { _, _, _ -> }) { _, _ ->
            calls.incrementAndGet()
            throw IwlsException.Transient("No route")
        }
        queue.activityStarted()
        val selection = MutableStateFlow(listOf(station))
        var automatic = worker.launch { queue.fitWhileStarted(selection) }
        queue.states.first { it[station] == TideDownloadState.WAITING_TO_RETRY }
        automatic.cancelAndJoin()
        queue.states.first { station !in it }
        automatic = worker.launch { queue.fitWhileStarted(selection) }
        queue.states.first { it[station] == TideDownloadState.WAITING_TO_RETRY }
        // Removed and re-added faster than the loop observes: the selection conflates to an equal list.
        selection.value = emptyList()
        queue.states.first { station !in it }
        selection.value = listOf(station)
        queue.states.first { it[station] == TideDownloadState.WAITING_TO_RETRY }
        // The 60-second backoff survives both the restart and leaving the selection.
        assertEquals(1, calls.get())
        automatic.cancelAndJoin()
    }

    @Test fun overlappingCallersShareOneLoopThatOutlivesTheFirst() = withQueue { worker, catalog, store, models ->
        val recovery = MutableStateFlow(0L)
        val calls = AtomicInteger()
        val fail = CompletableDeferred<Unit>()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), recovery, fit = { _, _, _ -> }) { _, _ ->
            if (calls.incrementAndGet() == 1) {
                fail.await()
                throw IwlsException.Transient("No route")
            }
            points
        }
        queue.activityStarted()
        val selection = MutableStateFlow(listOf(station))
        // A second activity instance: the first caller starts the transfer and stops after the second joins.
        val leaving = worker.launch { queue.fitWhileStarted(selection) }
        queue.states.first { it[station] == TideDownloadState.DOWNLOADING }
        val staying = worker.launch { queue.fitWhileStarted(selection) }
        delay(200)
        leaving.cancelAndJoin()
        fail.complete(Unit)
        queue.states.first { it[station] == TideDownloadState.WAITING_TO_RETRY }
        // The row is not orphaned: the shared loop still retries it.
        recovery.value++
        withTimeout(5_000) { while (models.read(station, ModelKind.TIDE_PREVIEW) !is StoredModel.Ready) delay(10) }
        assertEquals(2, calls.get())
        staying.cancelAndJoin()
    }

    @Test fun progressCountsFittableCandidatesAndWhatRemains() = withQueue { worker, catalog, store, models ->
        val unknown = StationId("missing-station")
        val release = CompletableDeferred<Unit>()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), fit = { _, _, _ -> }) { _, _ ->
            release.await()
            throw IwlsException.Transient("No route")
        }
        assertNull(queue.progress.value)
        queue.backgroundStarted()
        val automatic = worker.launch { queue.fitWhileStarted(MutableStateFlow(listOf(unknown, station))) }
        // The unknown station is passed over and leaves the count; the Canadian one is still pending.
        val running = queue.progress.first { it != null && unknown !in it.stations }!!
        assertEquals(setOf(station), running.stations)
        assertEquals(setOf(station), running.pending)
        release.complete(Unit)
        val waiting = queue.progress.first { it?.waiting == setOf(station) }!!
        assertEquals(setOf(station), waiting.pending)
        automatic.cancelAndJoin()
        queue.progress.first { it == null }
    }

    @Test fun aVisitRetriesAStationThatFailedWhileTheLoopKeptRunning() = withQueue { worker, catalog, store, models ->
        val calls = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), fit = { _, _, _ -> }) { _, _ ->
            if (calls.incrementAndGet() == 1) throw IwlsException.Permanent("unavailable")
            points
        }
        queue.activityStarted()
        // A background run keeps the loop going after the activity stops.
        queue.backgroundStarted()
        val automatic = worker.launch { queue.fitWhileStarted(MutableStateFlow(listOf(station))) }
        queue.progress.first { it?.failed == setOf(station) }
        assertEquals(TideDownloadState.RETRY, queue.states.value[station])
        // A rotation is not a visit either.
        queue.activityStopped(changingConfigurations = true)
        queue.activityStarted()
        delay(300)
        assertEquals(1, calls.get())
        queue.activityStopped()
        // The run starting or ending is not a visit.
        queue.backgroundStarted()
        queue.backgroundStopped()
        delay(300)
        assertEquals(1, calls.get())
        queue.activityStarted()
        queue.progress.first { it != null && it.failed.isEmpty() && it.pending.isEmpty() }
        assertEquals(2, calls.get())
        assertNull(queue.states.value[station])
        automatic.cancelAndJoin()
    }

    private val fittedTide = org.json.JSONObject("""{"offset":2.0,"constituents":[{"name":"M2","amplitude":1.0,"phase":15}]}""")
    private fun ready(queue: TidePreviewDownloads) = BackgroundDownloadCount.of(queue.progress.value, queue.states.value, emptyList(), false).ready

    @Test fun aStationWithARequestedDownloadIsNotReadyUntilThatDownloadEnds() = withQueue { worker, catalog, store, models ->
        val release = CompletableDeferred<Unit>()
        val fits = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), fit = { _, _, _ ->
                fits.incrementAndGet()
                models.write(station, ModelKind.TIDE, fittedTide)
            }) { _, _ ->
            release.await()
            points
        }
        queue.activityStarted()
        queue.request(station)
        queue.states.first { it[station] == TideDownloadState.DOWNLOADING }
        val automatic = worker.launch { queue.fitWhileStarted(MutableStateFlow(listOf(station))) }
        queue.progress.first { it != null }
        delay(300)
        assertEquals(setOf(station), queue.progress.value!!.pending)
        assertEquals(0, ready(queue))
        release.complete(Unit)
        queue.progress.first { it != null && it.pending.isEmpty() }
        assertEquals(1, ready(queue))
        // The loop found the requested download's model and did not fit again.
        assertEquals(1, fits.get())
        assertNull(queue.states.value[station])
        automatic.cancelAndJoin()
    }

    @Test fun aRequestThatReplacesTheLoopsOwnJobKeepsTheStationPending() = withQueue { worker, catalog, store, models ->
        val release = CompletableDeferred<Unit>()
        val fits = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), fit = { _, _, _ ->
                fits.incrementAndGet()
                release.await()
                models.write(station, ModelKind.TIDE, fittedTide)
            }) { _, _ -> points }
        queue.activityStarted()
        val automatic = worker.launch { queue.fitWhileStarted(MutableStateFlow(listOf(station))) }
        while (fits.get() < 1) delay(10)
        queue.request(station)
        while (fits.get() < 2) delay(10)
        delay(300)
        assertEquals(setOf(station), queue.progress.value!!.pending)
        assertEquals(0, ready(queue))
        release.complete(Unit)
        queue.progress.first { it != null && it.pending.isEmpty() }
        assertEquals(1, ready(queue))
        assertEquals(2, fits.get())
        automatic.cancelAndJoin()
    }

    @Test fun aStationWhoseRequestWasOnlyAPreviewIsFittedAfterIt() = withQueue { worker, catalog, store, models ->
        val release = CompletableDeferred<Unit>()
        val fits = AtomicInteger()
        store.requestPreviews(listOf(station))
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), fit = { _, _, _ ->
                fits.incrementAndGet()
                models.write(station, ModelKind.TIDE, fittedTide)
            }) { _, _ ->
            release.await()
            points
        }
        queue.activityStarted()
        queue.states.first { it[station] == TideDownloadState.DOWNLOADING }
        val automatic = worker.launch { queue.fitWhileStarted(MutableStateFlow(listOf(station))) }
        queue.progress.first { it != null }
        delay(300)
        assertEquals(0, fits.get())
        assertEquals(0, ready(queue))
        release.complete(Unit)
        queue.progress.first { it != null && it.pending.isEmpty() }
        assertEquals(1, fits.get())
        assertEquals(1, ready(queue))
        automatic.cancelAndJoin()
    }

    @Test fun aRequestThatFailedForGoodIsNotTriedAgainUntilTheNextVisit() = withQueue { worker, catalog, store, models ->
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), fit = { _, _, _ -> }) { _, _ ->
            if (calls.incrementAndGet() == 1) {
                release.await()
                throw IwlsException.Permanent("unavailable")
            }
            points
        }
        // Two activities, as in split screen.
        queue.activityStarted()
        queue.activityStarted()
        queue.backgroundStarted()
        queue.request(station)
        queue.states.first { it[station] == TideDownloadState.DOWNLOADING }
        val automatic = worker.launch { queue.fitWhileStarted(MutableStateFlow(listOf(station))) }
        queue.progress.first { it != null }
        // Progress is published before the loop reaches the station; give it time to find the request there.
        delay(300)
        release.complete(Unit)
        queue.progress.first { it?.failed == setOf(station) }
        delay(300)
        assertEquals(1, calls.get())
        assertEquals(TideDownloadState.RETRY, queue.states.value[station])
        // Both rotating together is not a visit; the next real start is.
        queue.activityStopped(changingConfigurations = true)
        queue.activityStopped(changingConfigurations = true)
        queue.activityStarted()
        queue.activityStarted()
        delay(300)
        assertEquals(1, calls.get())
        queue.activityStopped()
        queue.activityStarted()
        queue.progress.first { it != null && it.failed.isEmpty() && it.pending.isEmpty() }
        assertEquals(2, calls.get())
        automatic.cancelAndJoin()
    }

    @Test fun aVisitRetriesAFailedStationWhileAnotherWaitsOutItsBackoff() = withQueue { worker, catalog, store, models ->
        val other = StationId("chs-addenbroke-island")
        val calls = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), fit = { _, _, _ -> }) { identity, _ ->
            if (identity.id == other) throw IwlsException.Transient("No route")
            if (calls.incrementAndGet() == 1) throw IwlsException.Permanent("unavailable")
            points
        }
        queue.activityStarted()
        val automatic = worker.launch { queue.fitWhileStarted(MutableStateFlow(listOf(station, other))) }
        queue.progress.first { it?.failed == setOf(station) && it.waiting == setOf(other) }
        // The loop now sleeps until the other station's 60-second backoff ends.
        queue.backgroundStarted()
        queue.activityStopped()
        queue.activityStarted()
        withTimeout(5_000) { queue.progress.first { it != null && it.failed.isEmpty() && station !in it.pending } }
        assertEquals(2, calls.get())
        automatic.cancelAndJoin()
    }

    @Test fun aRequestedDownloadWaitsToRetryAndRetryNowRestartsIt() = withQueue { worker, catalog, store, models ->
        val calls = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), fit = { _, _, _ -> }) { _, _ ->
            if (calls.incrementAndGet() == 1) throw IwlsException.Transient("No route")
            points
        }
        queue.activityStarted()
        queue.request(station)
        queue.states.first { it[station] == TideDownloadState.WAITING_TO_RETRY }
        queue.retry(station)
        // Well inside the job's own 60-second backoff.
        withTimeout(5_000) { store.state.first { station !in it.getOrThrow().previewRequested } }
        assertEquals(2, calls.get())
    }

    @Test fun managerRetryRestartsABackedOffManualReference() = withQueue { worker, catalog, store, models ->
        val fits = AtomicInteger()
        store.requestDownloads(listOf(station))
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), referencePortIds = { setOf(station) }, fit = { _, _, _ ->
                if (fits.incrementAndGet() == 1) throw IwlsException.Transient("No route")
            }) { _, _ -> error("A reference fit needs no preview") }
        queue.activityStarted()
        queue.states.first { it[station] == TideDownloadState.WAITING_TO_RETRY }
        queue.retry(station)
        // Well inside the manual job's own 60-second backoff.
        withTimeout(5_000) { store.state.first { station !in it.getOrThrow().requested } }
        assertEquals(2, fits.get())
        assertFalse(station in store.state.first().getOrThrow().previewRequested)
    }

    @Test fun deferredGateReferenceRetriesAsAReferenceFromTheManager() = withQueue { worker, catalog, store, models ->
        val gate = StationId("chs-malibu-rapids")
        val fits = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), referencePortIds = { setOf(station) },
            gateReferences = { mapOf(gate to station) }, fit = { port, _, _ ->
                assertEquals(station, port.id)
                if (fits.incrementAndGet() == 1) throw IwlsException.Transient("No route")
                // A real fit saves the reference tide; without it the cleared backoff lets the automatic
                // loop find the gate unfitted and fit it again.
                models.write(station, ModelKind.TIDE, org.json.JSONObject(
                    """{"offset":2.0,"constituents":[{"name":"M2","amplitude":1.0,"phase":15}]}"""))
            }) { _, _ -> error("A reference fit needs no preview") }
        queue.activityStarted()
        val automatic = worker.launch { queue.fitWhileStarted(MutableStateFlow(listOf(gate))) }
        queue.states.first { it[station] == TideDownloadState.WAITING_TO_RETRY }
        queue.retry(station)
        while (fits.get() < 2) delay(10)
        queue.states.first { station !in it }
        store.state.first { station !in it.getOrThrow().requested }
        assertEquals(2, fits.get())
        val intent = store.state.first().getOrThrow()
        assertFalse(station in intent.previewRequested || station in intent.tideFitRequested)
        automatic.cancelAndJoin()
    }

    @Test fun newlyValidatedNetworkWakesTransientBackoff() = withQueue { worker, catalog, store, models ->
        val network = TideDownloadNetwork()
        network.update(online = true, restricted = false, validated = false)
        val calls = AtomicInteger()
        val fetching = CompletableDeferred<Unit>()
        val response = CompletableDeferred<Unit>()
        val queue = TidePreviewDownloads(worker, store, models, catalog, network.paused,
            AndroidPredictionRepository(context, models), network.recovery, fit = { _, _, _ -> }) { _, _ ->
            if (calls.incrementAndGet() == 1) throw IwlsException.Transient("No route")
            fetching.complete(Unit)
            response.await()
            points
        }
        queue.activityStarted()
        queue.request(station)
        queue.states.first { it[station] == TideDownloadState.WAITING_TO_RETRY }
        network.update(online = true, restricted = false, validated = true)
        network.update(online = true, restricted = false, validated = true)
        assertEquals(1L, network.recovery.value)
        fetching.await()
        network.update(online = true, restricted = false, validated = false)
        network.update(online = true, restricted = false, validated = true)
        response.complete(Unit)
        queue.states.first { it.isEmpty() }
        assertEquals(2, calls.get())
        assertTrue(models.read(station, ModelKind.TIDE_PREVIEW) is StoredModel.Ready)
    }

    @Test fun foregroundRequestPublishesPreviewBeforeFittingAndResumesWithoutFetchingItAgain() = withQueue { worker, catalog, store, models ->
        val fitting = CompletableDeferred<Unit>()
        val resumed = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        val previewCalls = AtomicInteger()
        val network = MutableStateFlow<TideDownloadState?>(null)
        val queue = TidePreviewDownloads(worker, store, models, catalog, network,
            AndroidPredictionRepository(context, models), fit = { _, _, _ ->
                if (attempts.incrementAndGet() == 1) {
                    fitting.complete(Unit)
                    awaitCancellation()
                }
                resumed.complete(Unit)
                finish.await()
                models.write(station, ModelKind.TIDE, org.json.JSONObject(
                    """{"offset":2.0,"constituents":[{"name":"M2","amplitude":1.0,"phase":15}]}"""))
            }) { _, at ->
            previewCalls.incrementAndGet()
            listOf(TidePoint(at.minusSeconds(300), 2.0), TidePoint(at.plusSeconds(300), 2.5))
        }
        store.requestDownloads(listOf(station)) // A derived gate also needs this reference tide.
        queue.activityStarted()
        queue.request(station)
        fitting.await()
        assertTrue(models.read(station, ModelKind.TIDE_PREVIEW) is StoredModel.Ready)
        assertEquals(StoredModel.Missing, models.read(station, ModelKind.TIDE))
        network.value = TideDownloadState.DATA_SAVER
        queue.states.first { it[station] == TideDownloadState.DATA_SAVER }
        assertTrue(station in store.state.first().getOrThrow().requested)
        network.value = null
        resumed.await()
        finish.complete(Unit)
        store.state.first { station !in it.getOrThrow().tideFitRequested }
        assertTrue(models.read(station, ModelKind.TIDE) is StoredModel.Ready)
        assertTrue(station in store.state.first().getOrThrow().requested)
        queue.request(station)
        store.state.first { station !in it.getOrThrow().tideFitRequested }
        assertEquals(3, attempts.get())
        assertEquals(1, previewCalls.get())
    }

    @Test fun explicitRequestPromotesAnInFlightRestoredPreview() = withQueue { worker, catalog, store, models ->
        store.requestPreviews(listOf(station))
        val fetching = CompletableDeferred<Unit>()
        val releasePreview = CompletableDeferred<Unit>()
        val manualFit = CompletableDeferred<Boolean>()
        val fetches = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), fit = { _, _, manual ->
                assertTrue(models.read(station, ModelKind.TIDE_PREVIEW) is StoredModel.Ready)
                manualFit.complete(manual)
            }) { _, at ->
            fetches.incrementAndGet()
            fetching.complete(Unit)
            releasePreview.await()
            listOf(TidePoint(at.minusSeconds(300), 1.0), TidePoint(at.plusSeconds(300), 2.0))
        }
        queue.activityStarted()
        fetching.await()
        queue.request(station)
        assertTrue(station in store.state.first().getOrThrow().tideFitRequested)
        releasePreview.complete(Unit)
        assertTrue(manualFit.await())
        store.state.first { station !in it.getOrThrow().previewRequested }
        assertEquals(1, fetches.get())
    }

    @Test fun restoredRequestWaitsForAllowedNetworkAndPublishesPreview() = withQueue { worker, catalog, store, models ->
        store.requestDownloads(listOf(station))
        store.requestPreviews(listOf(station))
        val network = MutableStateFlow<TideDownloadState?>(TideDownloadState.WAITING_FOR_NETWORK)
        val calls = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, network, AndroidPredictionRepository(context, models), fit = { _, _, _ -> }) { _, _ ->
            calls.incrementAndGet()
            points
        }
        queue.activityStarted()
        queue.states.first { it[station] == TideDownloadState.WAITING_FOR_NETWORK }
        network.value = TideDownloadState.DATA_SAVER
        queue.states.first { it[station] == TideDownloadState.DATA_SAVER }
        assertEquals(0, calls.get())
        network.value = null
        store.state.first { station !in it.getOrThrow().previewRequested }
        assertTrue(station in store.state.first().getOrThrow().requested)
        val record = (models.read(station, ModelKind.TIDE_PREVIEW) as StoredModel.Ready).record
        assertEquals(now.toString(), record.getJSONArray("samples").getJSONObject(0).getString("time"))
        assertEquals(2.5, record.getJSONArray("samples").getJSONObject(1).getDouble("height"), 0.0)
        assertEquals(StoredModel.Missing, models.read(station, ModelKind.TIDE))
        assertEquals(1, calls.get())
    }

    @Test fun withdrawnAndUnknownPreviewsReleaseOnlyTheirOwnRequest() = withQueue { worker, catalog, store, models ->
        val ids = setOf(StationId("chs-aulatsivik-point"), StationId("missing-station"))
        store.requestDownloads(ids)
        store.requestPreviews(ids)
        val calls = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), fit = { _, _, _ -> }) { _, _ ->
            calls.incrementAndGet()
            points
        }
        queue.activityStarted()
        val restored = store.state.first { it.getOrThrow().previewRequested.isEmpty() }.getOrThrow()
        assertEquals(ids, restored.requested)
        assertEquals(0, calls.get())
    }

    @Test fun cancellationDuringFetchPreservesOldPreviewAndExplicitRetryResumes() = withQueue { worker, catalog, store, models ->
        store.requestDownloads(listOf(station))
        models.write(station, ModelKind.TIDE_PREVIEW, org.json.JSONObject().put("old", true))
        val started = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null), AndroidPredictionRepository(context, models), fit = { _, _, _ -> }) { _, _ ->
            if (calls.incrementAndGet() == 1) {
                started.complete(Unit)
                try { awaitCancellation() } finally { throw java.io.IOException("cancelled transport") }
            }
            points
        }
        queue.activityStarted()
        queue.request(station)
        started.await()
        queue.cancel(station)
        val cancelled = store.state.first().getOrThrow()
        assertTrue(station in cancelled.cancelled)
        assertFalse(station in cancelled.previewRequested)
        assertTrue(station in cancelled.requested)
        assertTrue((models.read(station, ModelKind.TIDE_PREVIEW) as StoredModel.Ready).record.getBoolean("old"))
        queue.request(station)
        store.state.first { station !in it.getOrThrow().previewRequested }
        assertFalse(station in store.state.first().getOrThrow().cancelled)
        assertEquals(2, calls.get())
        assertTrue((models.read(station, ModelKind.TIDE_PREVIEW) as StoredModel.Ready).record.has("samples"))
    }

    @Test fun permanentFailureReleasesDurableRequestAndManualRetryRestartsIt() = withQueue { worker, catalog, store, models ->
        val calls = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog, MutableStateFlow(null),
            AndroidPredictionRepository(context, models), fit = { _, _, _ -> }) { _, _ ->
            if (calls.incrementAndGet() == 1) throw io.openwaters.slackwater.iwls.IwlsException.Permanent("unavailable")
            points
        }
        queue.activityStarted()
        queue.request(station)
        queue.states.first { it[station] == TideDownloadState.RETRY }
        assertFalse(station in store.state.first().getOrThrow().previewRequested)
        queue.request(station)
        store.state.first { station !in it.getOrThrow().previewRequested }
        assertEquals(2, calls.get())
    }

    @Test fun publicationBeforeProcessDeathReleasesRestoredRequestOffline() = withQueue { worker, catalog, store, models ->
        val fit = StationId("chs-mill-bay")
        val instant = Instant.now()
        val samples = org.json.JSONArray()
        for (offset in listOf(-300L, 300L)) samples.put(org.json.JSONObject()
            .put("height", 1.0).put("time", instant.plusSeconds(offset).toString()))
        models.write(station, ModelKind.TIDE_PREVIEW, org.json.JSONObject().put("samples", samples))
        models.write(fit, ModelKind.TIDE, org.json.JSONObject(
            """{"offset":1.387,"constituents":[{"name":"M2","amplitude":1.5,"phase":10}]}"""))
        store.requestPreviews(listOf(station, fit))
        val calls = AtomicInteger()
        val queue = TidePreviewDownloads(worker, store, models, catalog,
            MutableStateFlow(TideDownloadState.WAITING_FOR_NETWORK), AndroidPredictionRepository(context, models), fit = { _, _, _ -> }) { _, _ ->
            calls.incrementAndGet()
            points
        }
        queue.activityStarted()
        store.state.first { it.getOrThrow().previewRequested.isEmpty() }
        assertEquals(0, calls.get())
        assertEquals(setOf(station), models.storedIds(ModelKind.TIDE_PREVIEW))
    }

    @Test fun lastActivityStoppingCancelsTransferAndForegroundResumesDurableIntent() = withQueue { worker, catalog, store, models ->
        val calls = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val queue = TidePreviewDownloads(worker, store, models, catalog,
            MutableStateFlow(null), AndroidPredictionRepository(context, models), fit = { _, _, _ -> }) { _, _ ->
            if (calls.incrementAndGet() == 1) {
                started.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
            points
        }
        queue.request(station)
        queue.activityStarted()
        queue.activityStarted()
        started.await()
        queue.activityStopped()
        assertEquals(TideDownloadState.DOWNLOADING, queue.states.value[station])
        queue.activityStopped()
        cancelled.await()
        queue.states.first { it[station] == TideDownloadState.QUEUED }
        assertTrue(station in store.state.first().getOrThrow().previewRequested)
        assertEquals(StoredModel.Missing, models.read(station, ModelKind.TIDE_PREVIEW))
        queue.activityStarted()
        store.state.first { it.getOrThrow().previewRequested.isEmpty() }
        assertEquals(2, calls.get())
    }
}
