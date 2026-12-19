package io.openwaters.slackwater.android.data

import io.openwaters.slackwater.android.core.prediction.TimeSpan
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.iwls.IwlsException
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class OnlineGateDownloadsTest {
    private val day = LocalDate.parse("2026-11-07")
    private val now = Instant.parse("2026-11-07T00:00:00Z")
    private val gate = StationIdentity(StationId("chs-test"), "Test", "", 0.0, 0.0, StationKind.CanadianCurrent, timezone = "UTC")
    private var blocks = emptyList<TimeSpan>()
    private val full = TimeSpan(now.minusSeconds(2 * 86400L), now.plusSeconds(30 * 86400L))
    private val network = MutableStateFlow(true)
    private val saver = MutableStateFlow(false)
    private fun downloadsWithVectors(
        station: suspend (StationId) -> StationIdentity?, coverage: suspend (StationId) -> List<TimeSpan>,
        save: suspend (StationIdentity, Instant, Instant) -> Unit,
        online: MutableStateFlow<Boolean>, restricted: MutableStateFlow<Boolean>, clock: () -> Instant,
        retryDelayMillis: Long = 60_000,
    ) = OnlineGateDownloads(station, coverage, { gate, anchor, today, _ ->
        save(gate, anchor, today)
        blocks.maxOfOrNull { it.end }
    }, online, restricted, clock, retryDelayMillis)

    private fun service(fetch: suspend () -> Unit) =
        downloadsWithVectors({ gate }, { blocks }, { _, _, _ -> fetch() }, network, saver, { now }, retryDelayMillis = 1)

    @Test fun manualRetryStartsANewBoundedCycleAndCoverageSurvivesOffline() = runBlocking {
        var tries = 0
        val downloads = service { if (++tries < 3) throw IwlsException.Transient("offline") else blocks = listOf(full) }
        assertFalse(downloads.fetch(gate.id, day))
        assertFalse(downloads.fetch(gate.id, day))
        assertEquals(2, tries)
        assertTrue(downloads.fetch(gate.id, day, manual = true))
        network.value = false
        assertTrue(downloads.fetch(gate.id, day))
        assertEquals(3, tries)
    }

    @Test fun coveredWeekRefreshIsQuietAndAtMostOncePerDay() = runBlocking {
        blocks = listOf(full.copy(end = now.plusSeconds(15 * 86400L)))
        var tries = 0
        val downloads = service { tries++; throw IwlsException.Transient("unavailable") }
        saver.value = true
        downloads.refreshIfStale(gate.id, day)
        assertEquals(0, tries)
        saver.value = false
        repeat(2) { downloads.refreshIfStale(gate.id, day) }
        assertEquals(1, tries)
        assertTrue(downloads.weekStates.value.isEmpty())
    }

    @Test fun dataSaverAllowsPrefetchOnlyWhenTheWeekNeedsCoverage() = runBlocking {
        var attempts = 0
        saver.value = true
        val downloads = service {
            attempts++
            blocks = listOf(full.copy(end = now.plusSeconds(15 * 86400L)))
        }
        downloads.prefetch(listOf(gate.id))
        downloads.prefetch(listOf(gate.id))
        assertEquals(1, attempts)
    }

    @Test fun prefetchAndDetailShareTheSameTransferEvenInDataSaver() = runBlocking {
        var tries = 0
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val downloads = service { tries++; entered.complete(Unit); release.await(); blocks = listOf(full) }
        saver.value = true
        val request = launch { downloads.fetch(gate.id, day) }
        entered.await()
        val prefetch = launch { downloads.prefetch(listOf(gate.id)) }
        release.complete(Unit)
        joinAll(request, prefetch)
        assertEquals(1, tries)
    }

    @Test fun manualRetryInterruptsBackoffAndPreservesCallerHold() = runBlocking {
        var tries = 0
        val downloads = downloadsWithVectors({ gate }, { blocks }, { _, _, _ ->
            if (++tries == 1) throw IwlsException.Transient("temporary")
            blocks = listOf(full)
        }, network, saver, { now }, retryDelayMillis = 60_000)
        val automatic = async { downloads.fetch(gate.id, day) }
        downloads.weekStates.first { it[gate.id to day] == OnlineDownloadState.WAITING_TO_RETRY }
        assertTrue(withTimeout(5_000) { downloads.fetch(gate.id, day, manual = true) })
        assertFalse(automatic.await())
        assertEquals(2, tries)
    }

    @Test fun cancelledBackoffWithdrawsTheRetryNotice() = runBlocking {
        val downloads = downloadsWithVectors({ gate }, { blocks }, { _, _, _ -> throw IwlsException.Transient("retry") },
            network, saver, { now }, retryDelayMillis = 60_000)
        val job = launch { downloads.fetch(gate.id, day) }
        downloads.weekStates.first { it[gate.id to day] == OnlineDownloadState.WAITING_TO_RETRY }
        job.cancelAndJoin()
        assertNull(downloads.weekStates.value[gate.id to day])
    }

    @Test fun cancellingQuietRefreshKeepsItEligibleOnTheSameDay() = runBlocking {
        blocks = listOf(full.copy(end = now.plusSeconds(15 * 86400L)))
        val started = CompletableDeferred<Unit>()
        var attempts = 0
        val downloads = service {
            if (++attempts == 1) {
                started.complete(Unit)
                awaitCancellation()
            }
            blocks = listOf(full)
        }
        val job = launch { downloads.refreshIfStale(gate.id, day) }
        started.await()
        job.cancelAndJoin()
        downloads.refreshIfStale(gate.id, day)
        assertEquals(2, attempts)
    }

    /** Three gates whose downloads record their order; the first gate's download waits for [release]. */
    private inner class Ordered {
        val second = gate.copy(id = StationId("second"))
        val opened = gate.copy(id = StationId("opened"))
        val firstStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val order: MutableList<StationId> = java.util.Collections.synchronizedList(mutableListOf())
        val secondAsked = java.util.concurrent.CountDownLatch(1)
        private val active = java.util.concurrent.atomic.AtomicInteger()
        private val stations = listOf(gate, second, opened).associateBy { it.id }
        /** Runs as a request checks a gate's saved weeks. */
        var checking: suspend (StationId) -> Unit = {}
        val downloads = downloadsWithVectors(stations::get, { id ->
            checking(id)
            if (id in order) listOf(full) else emptyList()
        }, { station, _, _ ->
            assertEquals(1, active.incrementAndGet())
            try {
                if (station.id == gate.id) {
                    firstStarted.complete(Unit)
                    release.await()
                }
                if (station.id == second.id) secondAsked.countDown()
                order.add(station.id)
            } finally {
                active.decrementAndGet()
            }
        }, network, saver, { now })

        suspend fun shows(id: StationId, on: LocalDate = day) = withTimeout(5_000) {
            downloads.weekStates.first { it[id to on] == OnlineDownloadState.DOWNLOADING }
        }
    }

    @Test fun waitingPrefetchReportsTheQueuedWeekBeforeItGetsATransferTicket() = runBlocking {
        val test = Ordered()
        val downloads = test.downloads
        val first = launch { downloads.prefetch(listOf(gate.id)) }
        val queued = launch {
            test.firstStarted.await()
            downloads.prefetch(listOf(test.second.id))
        }
        try {
            withTimeout(5_000) { downloads.queuedWeek(test.second.id, day).first { it } }
            assertFalse(downloads.queuedWeek(test.second.id, day.plusDays(1)).first())
            assertFalse(test.second.id in downloads.queuedFor.first())
        } finally {
            test.release.complete(Unit)
        }
        joinAll(first, queued)
        assertFalse(downloads.queuedWeek(test.second.id, day).first())
    }

    @Test fun duplicatePrefetchDoesNotHideAnActiveOrFailedPageDownload() = runBlocking {
        val opened = gate.copy(id = StationId("opened"))
        val laneHeld = CompletableDeferred<Unit>()
        val releaseLane = CompletableDeferred<Unit>()
        val openedStarted = CompletableDeferred<Unit>()
        val failOpened = CompletableDeferred<Unit>()
        val saved = java.util.concurrent.atomic.AtomicBoolean(false)
        val downloads = downloadsWithVectors({ id -> if (id == gate.id) gate else opened }, { id ->
            if (id == gate.id && saved.get()) {
                laneHeld.complete(Unit)
                releaseLane.await()
                listOf(full)
            } else emptyList()
        }, { station, _, _ ->
            if (station.id == gate.id) saved.set(true) else {
                openedStarted.complete(Unit)
                failOpened.await()
                throw IwlsException.Permanent("Incomplete window")
            }
        }, network, saver, { now })
        val first = launch { downloads.prefetch(listOf(gate.id)) }
        try {
            withTimeout(5_000) { laneHeld.await() }
            val queued = launch { downloads.prefetch(listOf(opened.id)) }
            withTimeout(5_000) { downloads.queuedWeek(opened.id, day).first { it } }
            val page = async { downloads.fetch(opened.id, day) }
            withTimeout(5_000) { openedStarted.await() }
            assertFalse(downloads.queuedWeek(opened.id, day).first())
            failOpened.complete(Unit)
            assertFalse(withTimeout(5_000) { page.await() })
            assertEquals(OnlineDownloadState.FAILED, downloads.weekStates.value[opened.id to day])
            assertFalse(downloads.queuedWeek(opened.id, day).first())
            queued.cancelAndJoin()
        } finally {
            failOpened.complete(Unit)
            releaseLane.complete(Unit)
        }
        first.join()
    }

    // A page says it is downloading a moment before it waits for the transfer. A prefetch the lane admits in that
    // moment must still go behind it: the test releases the held transfer from inside the page's own notice, on the
    // page's thread, and holds that thread there until the next prefetch has said it is downloading too.
    @Test fun openedGateTakesPriorityOverWaitingPrefetches() = runBlocking {
        val test = Ordered()
        val second = test.second
        val opened = test.opened
        val downloads = test.downloads
        val first = launch { downloads.prefetch(listOf(gate.id)) }
        test.firstStarted.await()
        val queued = launch { downloads.prefetch(listOf(second.id, opened.id)) }
        // Counted once the second prefetch asks for the transfer, or takes it.
        val secondAsked = test.secondAsked
        val watcher = launch(Dispatchers.Default) {
            downloads.queuedFor.first { second.id in it }
            secondAsked.countDown()
        }
        val emptyBeforeRelease = CompletableDeferred<Boolean>()
        // Unconfined, the collector resumes inline on the thread that posts the notice.
        val releaser = launch(Dispatchers.Unconfined) {
            downloads.weekStates.first { it[opened.id to day] == OnlineDownloadState.DOWNLOADING }
            emptyBeforeRelease.complete(test.order.isEmpty())
            test.release.complete(Unit)
            // The bad ordering's chance: the next prefetch is admitted and asks for the transfer meanwhile.
            assertTrue(secondAsked.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
        val tap = async { downloads.fetch(opened.id, day) }
        assertTrue(withTimeout(5_000) { emptyBeforeRelease.await() })
        assertTrue(withTimeout(5_000) { tap.await() })
        joinAll(first, queued, releaser, watcher)
        assertEquals(listOf(gate.id, opened.id, second.id), test.order)
    }

    // A page still checking its saved weeks when the transfer frees has asked before a prefetch queued meanwhile, so
    // the prefetch waits for it rather than taking the free transfer.
    @Test fun aPageStillCheckingItsWeekGoesAheadOfAPrefetch() = runBlocking {
        val test = Ordered()
        val downloads = test.downloads
        val checkingStarted = CompletableDeferred<Unit>()
        val once = java.util.concurrent.atomic.AtomicBoolean()
        test.checking = { id ->
            if (id == test.opened.id && once.compareAndSet(false, true)) {
                checkingStarted.complete(Unit)
                runInterruptible { assertTrue(test.secondAsked.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
            }
        }
        val first = launch { downloads.prefetch(listOf(gate.id)) }
        test.firstStarted.await()
        val tap = async { downloads.fetch(test.opened.id, day) }
        checkingStarted.await()
        val watcher = launch(Dispatchers.Default) {
            downloads.queuedFor.first { test.second.id in it }
            test.secondAsked.countDown()
        }
        val queued = launch { downloads.prefetch(listOf(test.second.id)) }
        test.release.complete(Unit)
        assertTrue(withTimeout(5_000) { tap.await() })
        joinAll(first, queued, watcher)
        assertEquals(listOf(gate.id, test.opened.id, test.second.id), test.order)
    }

    // A page asking for another week of a gate whose prefetch already holds the gate waits on that prefetch, so the
    // prefetch goes ahead of a page that asked later.
    @Test fun aPageWaitingOnAGatesHoldPromotesItsPrefetch() = runBlocking {
        val test = Ordered()
        val downloads = test.downloads
        val tap = async { downloads.fetch(gate.id, day) }
        test.firstStarted.await()
        val prefetch = launch { downloads.prefetch(listOf(test.second.id)) }
        test.shows(test.second.id)
        val nextWeek = day.plusDays(7)
        val waiting = async { downloads.fetch(test.second.id, nextWeek) }
        test.shows(test.second.id, nextWeek)
        val later = async { downloads.fetch(test.opened.id, day) }
        test.shows(test.opened.id)
        test.release.complete(Unit)
        assertTrue(withTimeout(5_000) { tap.await() && waiting.await() && later.await() })
        prefetch.join()
        assertEquals(listOf(gate.id, test.second.id, test.opened.id), test.order)
    }

    // A page that joins a prefetch already queued for its week waits on it, so the prefetch goes ahead of a page that
    // asked later.
    @Test fun aPageJoiningAQueuedPrefetchPromotesIt() = runBlocking {
        val test = Ordered()
        val downloads = test.downloads
        val tap = async { downloads.fetch(gate.id, day) }
        test.firstStarted.await()
        val prefetch = launch { downloads.prefetch(listOf(test.second.id)) }
        test.shows(test.second.id)
        val joined = async { downloads.fetch(test.second.id, day) }
        withTimeout(5_000) { downloads.pagesWaitOn.first { test.second.id in it } }
        val later = async { downloads.fetch(test.opened.id, day) }
        test.shows(test.opened.id)
        test.release.complete(Unit)
        assertTrue(withTimeout(5_000) { tap.await() && joined.await() && later.await() })
        prefetch.join()
        assertEquals(listOf(gate.id, test.second.id, test.opened.id), test.order)
    }

    @Test fun invalidGateResponseDoesNotCancelOtherPrefetches() = runBlocking {
        val other = gate.copy(id = StationId("chs-other"))
        val saved = java.util.concurrent.ConcurrentHashMap<StationId, List<TimeSpan>>()
        var invalidAttempts = 0
        val downloads = downloadsWithVectors({ if (it == gate.id) gate else other }, { saved[it].orEmpty() },
            { station, _, _ ->
                if (station.id == gate.id) invalidAttempts++
                require(station.id != gate.id) { "invalid projected speed" }
                saved[station.id] = listOf(full)
            }, network, saver, { now })
        downloads.prefetch(listOf(gate.id, other.id))
        assertEquals(OnlineDownloadState.FAILED, downloads.weekStates.value[gate.id to day])
        assertEquals(listOf(full), saved[other.id])
        downloads.reconnected()
        assertFalse(downloads.fetch(gate.id, day))
        assertEquals(1, invalidAttempts)
        assertFalse(downloads.fetch(gate.id, day, manual = true))
        assertEquals(2, invalidAttempts)
    }

    @Test fun reconnectAllowsTransientStorageFailureToRecover() = runBlocking {
        var attempts = 0
        val downloads = service {
            if (++attempts == 1) throw IllegalStateException("temporary storage failure")
            blocks = listOf(full)
        }
        assertFalse(downloads.fetch(gate.id, day))
        assertFalse(downloads.fetch(gate.id, day))
        downloads.reconnected()
        assertNull(downloads.weekStates.value[gate.id to day])
        assertTrue(downloads.fetch(gate.id, day))
        assertEquals(2, attempts)
    }

    // Scrubber §4.2 and §17 scenario 25 at slackwater-ios 8ae73ec: a full-span fetch that comes back short is an end
    // only once its retry is spent, and until then a week it doesn't serve keeps its honesty state.
    @Test fun aShortFetchBecomesTheKnownEndOnlyOnceItsRetryIsSpent() = runBlocking {
        val short = full.copy(end = now.plusSeconds(3 * 86400L))
        var attempts = 0
        val downloads = downloadsWithVectors({ gate }, { blocks }, { _, _, _ -> attempts++; blocks = listOf(short) },
            network, saver, { now }, retryDelayMillis = 500)
        val request = async { downloads.fetch(gate.id, day) }
        downloads.weekStates.first { it[gate.id to day] == OnlineDownloadState.WAITING_TO_RETRY }
        assertTrue(downloads.knownEnds.value.isEmpty())
        assertTrue(withTimeout(5_000) { request.await() })
        assertEquals(short.end, downloads.knownEnds.value[gate.id])
        assertNull(downloads.weekStates.value[gate.id to day])
        assertEquals(2, attempts)
    }

    @Test fun aFailedOrOfflineFetchProvesNoEnd() = runBlocking {
        blocks = listOf(full.copy(end = now.plusSeconds(3 * 86400L)))
        val downloads = service { throw IwlsException.Transient("unavailable") }
        assertFalse(downloads.fetch(gate.id, day))
        network.value = false
        assertFalse(downloads.fetch(gate.id, day, manual = true))
        assertTrue(downloads.knownEnds.value.isEmpty())
    }

    // A gap in a response splits the saved blocks; the run before it is an edge with data beyond, not an end.
    @Test fun aGapInTheResponseIsNoEnd() = runBlocking {
        val gap = now.plusSeconds(3 * 86400L)
        val downloads = service { blocks = listOf(full.copy(end = gap), full.copy(start = gap.plusSeconds(1800))) }
        assertFalse(downloads.fetch(gate.id, day))
        assertEquals(OnlineDownloadState.FAILED, downloads.weekStates.value[gate.id to day])
        assertTrue(downloads.knownEnds.value.isEmpty())
    }

    @Test fun aQuietRefreshAlsoSpendsItsRetryBeforeMovingTheEnd() = runBlocking {
        val first = full.copy(end = now.plusSeconds(3 * 86400L))
        val later = full.copy(end = now.plusSeconds(4 * 86400L))
        var published = first
        var attempts = 0
        val downloads = service { attempts++; blocks = listOf(published) }
        assertTrue(downloads.fetch(gate.id, day))
        assertEquals(2, attempts)
        published = later
        downloads.refreshIfStale(gate.id, day)
        assertEquals(4, attempts)
        assertEquals(later.end, downloads.knownEnds.value[gate.id])
        assertTrue(downloads.weekStates.value.isEmpty())
    }

    @Test fun aFailedRetryLeavesTheExtendedRunTemporary() = runBlocking {
        val first = full.copy(end = now.plusSeconds(3 * 86400L))
        var published = first
        var attempts = 0
        val downloads = downloadsWithVectors({ gate }, { blocks }, { _, _, _ ->
            if (++attempts == 4) throw IwlsException.Transient("unavailable")
            blocks = listOf(published)
        }, network, saver, { now }, retryDelayMillis = 500)
        assertTrue(downloads.fetch(gate.id, day))
        published = full.copy(end = now.plusSeconds(4 * 86400L))
        val refresh = async { downloads.refreshIfStale(gate.id, day) }
        withTimeout(5_000) { while (attempts < 3) delay(10) }
        downloads.weekStates.first { it[gate.id to day] == OnlineDownloadState.WAITING_TO_RETRY }
        assertNull(downloads.knownEnds.value[gate.id])
        refresh.await()
        assertEquals(4, attempts)
        assertNull(downloads.knownEnds.value[gate.id])
        assertEquals(published, blocks.single())
        assertEquals(OnlineDownloadState.FAILED, downloads.weekStates.value[gate.id to day])
    }

    // Retry now during the wait is the retry: a second fetch as short as the first settles the end without another wait.
    @Test fun aManualFetchAsShortAsTheFirstSettlesTheEnd() = runBlocking {
        val short = full.copy(end = now.plusSeconds(3 * 86400L))
        var attempts = 0
        val downloads = downloadsWithVectors({ gate }, { blocks }, { _, _, _ -> attempts++; blocks = listOf(short) },
            network, saver, { now }, retryDelayMillis = 60_000)
        val first = async { downloads.fetch(gate.id, day) }
        downloads.weekStates.first { it[gate.id to day] == OnlineDownloadState.WAITING_TO_RETRY }
        assertTrue(withTimeout(5_000) { downloads.fetch(gate.id, day, manual = true) })
        assertEquals(short.end, downloads.knownEnds.value[gate.id])
        assertNull(downloads.weekStates.value[gate.id to day])
        assertEquals(2, attempts)
        assertFalse(first.await())
    }

    // Leaving the page during a quiet refresh's retry wait leaves the day's refresh to run again.
    @Test fun aRefreshLeftDuringItsRetryWaitRunsAgain() = runBlocking {
        val first = full.copy(end = now.plusSeconds(3 * 86400L))
        var published = first
        var attempts = 0
        val downloads = downloadsWithVectors({ gate }, { blocks }, { _, _, _ -> attempts++; blocks = listOf(published) },
            network, saver, { now }, retryDelayMillis = 60_000)
        val opened = async { downloads.fetch(gate.id, day) }
        withTimeout(5_000) { while (attempts < 1) delay(10) }
        downloads.fetch(gate.id, day, manual = true)
        opened.await()
        assertEquals(first.end, downloads.knownEnds.value[gate.id])
        published = full.copy(end = now.plusSeconds(4 * 86400L))
        val refresh = async { downloads.refreshIfStale(gate.id, day) }
        withTimeout(5_000) { while (attempts < 3) delay(10) }
        delay(100)
        refresh.cancelAndJoin()
        withTimeout(5_000) { downloads.refreshIfStale(gate.id, day) }
        assertEquals(4, attempts)
        assertEquals(published.end, downloads.knownEnds.value[gate.id])
    }

    @Test fun aContinuousExtensionLiftsTheEndEvenBeforeAGap() = runBlocking {
        val first = full.copy(end = now.plusSeconds(3 * 86400L))
        var attempts = 0
        val downloads = service {
            attempts++
            blocks = if (attempts <= 2) listOf(first)
                else listOf(first.copy(end = first.end.plusSeconds(86400)), full.copy(start = first.end.plusSeconds(86400 + 1800), end = now.plusSeconds(6 * 86400L)))
        }
        assertTrue(downloads.fetch(gate.id, day))
        assertEquals(first.end, downloads.knownEnds.value[gate.id])
        downloads.refreshIfStale(gate.id, day)
        assertEquals(3, attempts)
        assertNull(downloads.knownEnds.value[gate.id])
        assertEquals(first.end.plusSeconds(86400), blocks.first().end)
    }

    @Test fun anOfflineRetryCannotConfirmTheExtendedRun() = runBlocking {
        val first = full.copy(end = now.plusSeconds(3 * 86400L))
        var published = first
        var attempts = 0
        val downloads = downloadsWithVectors({ gate }, { blocks }, { _, _, _ ->
            attempts++
            blocks = listOf(published)
        }, network, saver, { now }, retryDelayMillis = 300)
        assertTrue(downloads.fetch(gate.id, day))
        published = full.copy(end = now.plusSeconds(4 * 86400L))
        val refresh = async { downloads.refreshIfStale(gate.id, day) }
        withTimeout(5_000) { while (attempts < 3) delay(10) }
        network.value = false
        refresh.await()
        assertEquals(3, attempts)
        assertNull(downloads.knownEnds.value[gate.id])
        assertEquals(published, blocks.single())
    }

    @Test fun aFailedRetryForAnEarlierWeekCannotConfirmAnExtension() = runBlocking {
        val earlier = day.minusDays(3)
        val first = full.copy(end = now.plusSeconds(3 * 86400L))
        var attempts = 0
        val downloads = downloadsWithVectors({ gate }, { blocks }, { _, anchor, _ ->
            attempts++
            when {
                attempts <= 2 -> blocks = listOf(first)
                attempts == 3 -> blocks = listOf(full.copy(start = anchor.minusSeconds(2 * 86400L), end = now.plusSeconds(4 * 86400L)))
                else -> throw IwlsException.Transient("unavailable")
            }
        }, network, saver, { now }, retryDelayMillis = 1)
        assertTrue(downloads.fetch(gate.id, day))
        assertEquals(first.end, downloads.knownEnds.value[gate.id])
        assertFalse(downloads.fetch(gate.id, earlier))
        assertEquals(4, attempts)
        assertNull(downloads.knownEnds.value[gate.id])
        assertEquals(OnlineDownloadState.FAILED, downloads.weekStates.value[gate.id to earlier])
    }

    // Scrubber §4.2 at slackwater-ios 8ae73ec measures short against the fetch's 30-day span, not the strip's window:
    // a block that serves the week but stops a fortnight early is an end too, once its retry is spent. The week is
    // served at once, and the retry runs behind it.
    @Test fun aFetchShortOfItsSpanButServingTheWeekBecomesTheEndAfterItsRetry() = runBlocking {
        val short = full.copy(end = now.plusSeconds(15 * 86400L))
        var attempts = 0
        val downloads = downloadsWithVectors({ gate }, { blocks }, { _, _, _ -> attempts++; blocks = listOf(short) },
            network, saver, { now }, retryDelayMillis = 300)
        assertTrue(downloads.fetch(gate.id, day))
        assertEquals(1, attempts)
        assertTrue(downloads.knownEnds.value.isEmpty())
        assertTrue(downloads.weekStates.value.isEmpty())
        assertEquals(short.end, withTimeout(5_000) { downloads.knownEnds.first { gate.id in it }[gate.id] })
        assertEquals(2, attempts)
        assertTrue(downloads.weekStates.value.isEmpty())
        // Offline, the later week the end reaches into is served by the saved block, cut at the end.
        network.value = false
        assertTrue(downloads.fetch(gate.id, day.plusDays(10)))
    }

    // A retry that comes back with the full span proves no end, and one that fails leaves none.
    @Test fun aServedShortFetchWhoseRetryReachesFurtherOrFailsLeavesNoEnd() = runBlocking {
        val short = full.copy(end = now.plusSeconds(15 * 86400L))
        var attempts = 0
        val downloads = downloadsWithVectors({ gate }, { blocks }, { _, _, _ ->
            attempts++
            blocks = listOf(if (attempts == 1) short else full)
        }, network, saver, { now }, retryDelayMillis = 1)
        assertTrue(downloads.fetch(gate.id, day))
        withTimeout(5_000) { while (attempts < 2) delay(10) }
        delay(50)
        assertTrue(downloads.knownEnds.value.isEmpty())
        val failing = downloadsWithVectors({ gate }, { blocks }, { _, _, _ ->
            if (++attempts == 3) blocks = listOf(short) else throw IwlsException.Transient("unavailable")
        }, network, saver, { now }, retryDelayMillis = 1)
        blocks = emptyList()
        assertTrue(failing.fetch(gate.id, day))
        withTimeout(5_000) { while (attempts < 4) delay(10) }
        delay(50)
        assertTrue(failing.knownEnds.value.isEmpty())
        assertTrue(failing.weekStates.value.isEmpty())
    }

    // Only growth of the first run invalidates its cutoff. The second run is disconnected.
    @Test fun onlyAnExtensionBeforeTheGapLiftsTheEnd() {
        for (overshoot in listOf(0L, 43200L)) runBlocking {
            blocks = emptyList()
            network.value = true
            val first = full.copy(end = now.plusSeconds(15 * 86400L))
            var attempts = 0
            val downloads = service {
                attempts++
                blocks = if (attempts <= 2) listOf(first)
                    else listOf(first.copy(end = first.end.plusSeconds(overshoot)), full.copy(start = first.end.plusSeconds(86400), end = now.plusSeconds(17 * 86400L)))
            }
            assertTrue(downloads.fetch(gate.id, day))
            assertEquals(first.end, withTimeout(5_000) { downloads.knownEnds.first { gate.id in it }[gate.id] })
            assertTrue(downloads.fetch(gate.id, day, manual = true))
            assertEquals(3, attempts)
            assertEquals("overshoot $overshoot", first.end.takeIf { overshoot == 0L }, downloads.knownEnds.value[gate.id])
            network.value = false
            assertEquals(overshoot == 0L, downloads.fetch(gate.id, day.plusDays(10)))
        }
    }

    // A daily refresh that served its week but came back short waits out its own retry, which settles the end; a
    // store that can't be read during that retry leaves the served week without a failure notice.
    @Test fun aServedRefreshSpendsItsOwnRetry() = runBlocking {
        val short = full.copy(end = now.plusSeconds(15 * 86400L))
        blocks = listOf(full.copy(end = now.plusSeconds(10 * 86400L)))
        var attempts = 0
        val downloads = downloadsWithVectors({ gate }, { blocks }, { _, _, _ -> attempts++; blocks = listOf(short) },
            network, saver, { now }, retryDelayMillis = 100)
        withTimeout(5_000) { downloads.refreshIfStale(gate.id, day) }
        assertEquals(2, attempts)
        assertEquals(short.end, downloads.knownEnds.value[gate.id])
        var reads = 0
        val failing = downloadsWithVectors({ gate }, { if (++reads > 2) throw java.io.IOException("unreadable") else blocks },
            { _, _, _ -> blocks = listOf(short.copy(end = short.end.plusSeconds(86400))) }, network, saver, { now }, retryDelayMillis = 1)
        assertTrue(withTimeout(5_000) { failing.refreshIfStale(gate.id, day.plusDays(1)) } == true)
        assertTrue(failing.weekStates.value.isEmpty())
    }

    @Test fun extensionLiftsTheEndEvenWhenTheRequestedDayRemainsUnavailable() = runBlocking {
        val first = full.copy(end = now.plusSeconds(3 * 86400L + 6 * 3600L))
        var attempts = 0
        val downloads = service {
            attempts++
            blocks = listOf(if (attempts <= 2) first else first.copy(end = now.plusSeconds(4 * 86400L + 12 * 3600L)))
        }
        assertTrue(downloads.fetch(gate.id, day))
        assertEquals(first.end, downloads.knownEnds.value[gate.id])
        assertFalse(downloads.fetch(gate.id, day.plusDays(5), manual = true))
        assertNull(downloads.knownEnds.value[gate.id])
        network.value = false
        assertFalse(downloads.fetch(gate.id, day))
    }

    // Update during a served refresh's retry wait fetches for itself, and that second fetch as short as the first
    // settles the end.
    @Test fun aManualFetchDuringAServedRefreshWaitFetchesAndSettlesTheEnd() = runBlocking {
        val short = full.copy(end = now.plusSeconds(15 * 86400L))
        var attempts = 0
        val downloads = downloadsWithVectors({ gate }, { blocks }, { _, _, _ -> attempts++; blocks = listOf(short) },
            network, saver, { now }, retryDelayMillis = 60_000)
        val refresh = launch { downloads.refreshIfStale(gate.id, day) }
        withTimeout(5_000) { while (attempts < 1) delay(10) }
        delay(50)
        assertTrue(withTimeout(5_000) { downloads.fetch(gate.id, day, manual = true) })
        assertEquals(2, attempts)
        assertEquals(short.end, downloads.knownEnds.value[gate.id])
        refresh.cancelAndJoin()
    }

    // A fetch for an earlier week that ends inside the saved data leaves the pending end's retry to run.
    @Test fun anEarlierWeeksFetchLeavesThePendingRetry() = runBlocking {
        val short = full.copy(end = now.plusSeconds(15 * 86400L))
        var attempts = 0
        val downloads = downloadsWithVectors({ gate }, { blocks }, { _, anchor, _ ->
            attempts++
            blocks = listOf(TimeSpan(minOf(anchor.minusSeconds(2 * 86400L), blocks.firstOrNull()?.start ?: anchor), short.end))
        }, network, saver, { now }, retryDelayMillis = 300)
        assertTrue(downloads.fetch(gate.id, day))
        assertTrue(downloads.fetch(gate.id, day.minusDays(20), manual = true))
        assertEquals(short.end, withTimeout(5_000) { downloads.knownEnds.first { gate.id in it }[gate.id] })
        assertEquals(3, attempts)
    }

    // A response that stops more than a sample or two before the month it asked for came back short.
    @Test fun aResponseHalfADayShortOfItsSpanIsShort() = runBlocking {
        val short = full.copy(end = now.plusSeconds(30 * 86400L - 43200))
        val downloads = service { blocks = listOf(short) }
        assertTrue(downloads.fetch(gate.id, day))
        assertEquals(short.end, withTimeout(5_000) { downloads.knownEnds.first { gate.id in it }[gate.id] })
        val nearlyFull = downloadsWithVectors({ gate }, { blocks }, { _, _, _ -> blocks = listOf(full.copy(end = full.end.minusSeconds(900))) },
            network, saver, { now }, retryDelayMillis = 1)
        assertTrue(nearlyFull.fetch(gate.id, day, manual = true))
        delay(100)
        assertTrue(nearlyFull.knownEnds.value.isEmpty())
    }

    // A prefetch that served its week but came back short spends its retry in its own job, and a page that joins it
    // meanwhile has its week at once.
    @Test fun aServedPrefetchRetriesInItsOwnJobWithoutHoldingUpAPage() = runBlocking {
        val short = full.copy(end = now.plusSeconds(15 * 86400L))
        var attempts = 0
        val downloads = downloadsWithVectors({ gate }, { blocks }, { _, _, _ -> attempts++; blocks = listOf(short) },
            network, saver, { now }, retryDelayMillis = 60_000)
        val prefetch = launch { downloads.prefetch(listOf(gate.id)) }
        withTimeout(5_000) { while (attempts < 1) delay(10) }
        delay(50)
        assertTrue(withTimeout(1_000) { downloads.fetch(gate.id, day) })
        assertTrue(prefetch.isActive)
        prefetch.cancelAndJoin()
        assertEquals(1, attempts)
        delay(100)
        assertEquals(1, attempts)
    }

    @Test fun aLaterPublicationLiftsTheKnownEnd() = runBlocking {
        val short = full.copy(end = now.plusSeconds(3 * 86400L))
        var published = short
        val downloads = service { blocks = listOf(published) }
        assertTrue(downloads.fetch(gate.id, day))
        assertEquals(short.end, downloads.knownEnds.value[gate.id])
        published = full
        assertTrue(downloads.fetch(gate.id, day, manual = true))
        assertTrue(downloads.knownEnds.value.isEmpty())
    }

    @Test fun incompleteResponseNeverClaimsCoverage() = runBlocking {
        var attempts = 0
        val downloads = service { attempts++; blocks = listOf(full.copy(start = now)) }
        assertFalse(downloads.fetch(gate.id, day))
        assertEquals(OnlineDownloadState.FAILED, downloads.weekStates.value[gate.id to day])
        downloads.reconnected()
        assertFalse(downloads.fetch(gate.id, day))
        assertEquals(1, attempts)
    }

    @Test fun storedEndAloneCannotConfirmAMissingOrChangedRetryVector() = runBlocking {
        val short = full.copy(end = now.plusSeconds(86400))
        for (retry in listOf(null, short.end.minusSeconds(900), short.end.plusSeconds(900))) {
            blocks = emptyList()
            val downloads = OnlineGateDownloads({ gate }, { blocks }, { _, _, _, pending ->
                blocks = listOf(short)
                if (pending == null) short.end else retry
            }, network, saver, { now }, retryDelayMillis = 1)
            assertFalse(downloads.fetch(gate.id, day))
            assertNull(downloads.knownEnds.value[gate.id])
        }
    }

    @Test fun shorterFreshVectorsCannotConfirmALongerSavedRun() = runBlocking {
        val saved = full.copy(end = now.plusSeconds(4 * 86400))
        blocks = listOf(saved)
        val downloads = OnlineGateDownloads({ gate }, { blocks }, { _, _, _, _ ->
            saved.end.minusSeconds(900)
        }, network, saver, { now }, retryDelayMillis = 1)
        assertFalse(downloads.fetch(gate.id, day))
        assertNull(downloads.knownEnds.value[gate.id])
    }

    @Test fun cancellingAfterSaveLiftsAContinuouslyExtendedCutoff() = checkCancelledSave(continuous = true)

    @Test fun cancellingAfterSaveKeepsACutoffBeforeAGap() = checkCancelledSave(continuous = false)

    private fun checkCancelledSave(continuous: Boolean) = runBlocking {
        val first = full.copy(end = now.plusSeconds(3 * 86400))
        var updating = false
        val committed = CompletableDeferred<Unit>()
        val downloads = service {
            if (!updating) blocks = listOf(first)
            else {
                blocks = if (continuous) listOf(full) else listOf(first, full.copy(start = first.end.plusSeconds(86400)))
                committed.complete(Unit)
                awaitCancellation()
            }
        }
        assertTrue(downloads.fetch(gate.id, day))
        assertEquals(first.end, downloads.knownEnds.value[gate.id])
        updating = true
        val refresh = launch { downloads.refreshIfStale(gate.id, day) }
        withTimeout(5000) { committed.await() }
        refresh.cancelAndJoin()
        assertEquals(first.end.takeUnless { continuous }, downloads.knownEnds.value[gate.id])
        network.value = false
        assertTrue(downloads.fetch(gate.id, day.plusDays(7)))
    }
}
