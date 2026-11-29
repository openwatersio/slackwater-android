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
    private fun service(fetch: suspend () -> Unit) =
        OnlineGateDownloads({ gate }, { blocks }, { _, _, _ -> fetch() }, network, saver, { now }, retryDelayMillis = 1)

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

    /** As iOS's onlineRefreshDue: an older axis-only download that reaches today's first instant still defers on Data Saver. */
    @Test fun dataSaverDefersWhileAnAxisOnlyDownloadReachesTodaysStart() = runBlocking {
        var attempts = 0
        saver.value = true
        var legacy = listOf(TimeSpan(now.minusSeconds(30 * 86400L), now))
        val downloads = OnlineGateDownloads({ gate }, { blocks }, { _, _, _ -> attempts++; blocks = listOf(full) },
            network, saver, { now }, retryDelayMillis = 1, axisOnlyCoverage = { legacy })
        downloads.prefetch(listOf(gate.id))
        assertEquals(0, attempts)
        legacy = listOf(TimeSpan(now.minusSeconds(30 * 86400L), now.minusSeconds(900)))
        downloads.prefetch(listOf(gate.id))
        assertEquals(1, attempts)
    }

    /** Opening a gate while a background refresh of it decides to wait still downloads it. */
    @Test fun openingAGateJoinedToADeferredRefreshFetches() = runBlocking {
        var attempts = 0
        saver.value = true
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val legacy = listOf(TimeSpan(now.minusSeconds(86400L), now.plusSeconds(10 * 86400L)))
        val downloads = OnlineGateDownloads({ gate }, { blocks }, { _, _, _ -> attempts++; blocks = listOf(full) },
            network, saver, { now }, retryDelayMillis = 1,
            axisOnlyCoverage = { reading.complete(Unit); release.await(); legacy })
        val prefetch = launch { downloads.prefetch(listOf(gate.id)) }
        reading.await()
        val opened = async { downloads.fetch(gate.id, day) }
        delay(100)
        release.complete(Unit)
        prefetch.join()
        assertTrue(opened.await())
        assertEquals(1, attempts)
    }

    /** As iOS's legacyOnlineNeedsRefresh: only a gate whose today rests on axis-only samples is queued for a refresh. */
    @Test fun aGateIsQueuedForRefreshWhileAxisOnlySamplesHoldItsToday() = runBlocking {
        val other = StationId("chs-other")
        val legacy = mutableMapOf(gate.id to listOf(TimeSpan(now.minusSeconds(86400L), now)))
        val vectors = mutableMapOf<StationId, List<TimeSpan>>()
        val downloads = OnlineGateDownloads({ if (it == gate.id) gate else null }, { vectors[it].orEmpty() }, { _, _, _ -> },
            network, saver, { now.plusSeconds(3600) }, retryDelayMillis = 1,
            axisOnlyCoverage = { legacy[it].orEmpty() }, storedGates = { setOf(gate.id, other) })
        assertEquals(setOf(gate.id), downloads.legacyRefreshes())
        // Vectors covering today end it, however far ahead the old samples reach.
        legacy[gate.id] = listOf(TimeSpan(now.plusSeconds(55 * 86400L), now.plusSeconds(87 * 86400L)))
        vectors[gate.id] = listOf(TimeSpan(now.minusSeconds(2 * 86400L), now.plusSeconds(30 * 86400L)))
        assertEquals(emptySet<StationId>(), downloads.legacyRefreshes())
        // Old samples that end before today's start can't be refreshed.
        vectors.clear()
        legacy[gate.id] = listOf(TimeSpan(now.minusSeconds(3 * 86400L), now.minusSeconds(1)))
        assertEquals(emptySet<StationId>(), downloads.legacyRefreshes())
    }

    /** A refresh waiting for another gate's transfer checks Data Saver again before it downloads. */
    @Test fun aRefreshAdmittedBeforeDataSaverTurnsOnStillWaits() = runBlocking {
        val other = StationIdentity(StationId("chs-other"), "Other", "", 0.0, 0.0, StationKind.CanadianCurrent, timezone = "UTC")
        val fetched = mutableListOf<StationId>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val downloads = OnlineGateDownloads({ id -> listOf(gate, other).firstOrNull { it.id == id } }, { emptyList() }, { station, _, _ ->
            fetched += station.id
            if (station.id == other.id) { entered.complete(Unit); release.await() }
        }, network, saver, { now }, retryDelayMillis = 1,
            axisOnlyCoverage = { if (it == gate.id) listOf(TimeSpan(now.minusSeconds(86400L), now.plusSeconds(86400L))) else emptyList() })
        val opened = launch { downloads.fetch(other.id, day) }
        entered.await()
        val refresh = launch { downloads.prefetch(listOf(gate.id)) }
        // The refresh has passed its first check and waits for the transfer the other gate holds.
        downloads.weekStates.first { it[gate.id to day] == OnlineDownloadState.DOWNLOADING }
        saver.value = true
        release.complete(Unit)
        refresh.join()
        opened.join()
        assertEquals(listOf(other.id), fetched)
    }

    /** A gate wanted only for an older download's refresh doesn't download at midnight once it no longer needs one. */
    @Test fun aLegacyOnlyGateThatStopsQualifyingAtMidnightDoesNotDownload() = runBlocking {
        var attempts = 0
        var checks = 0
        saver.value = true
        val legacy = listOf(TimeSpan(now.minusSeconds(86400L), now.plusSeconds(86400L - 60)))
        // The clock reads just before midnight until the first refresh has been deferred, then just after, so the
        // gate's next daily wake comes at once.
        val downloads = OnlineGateDownloads({ gate }, { emptyList() }, { _, _, _ -> attempts++ }, network, saver,
            { if (checks == 0) now.plusSeconds(86400L - 1) else now.plusSeconds(86400L + 1) }, retryDelayMillis = 1,
            axisOnlyCoverage = { checks++; legacy }, storedGates = { setOf(gate.id) })
        val watch = launch { downloads.prefetchWhileStarted(MutableStateFlow(setOf(gate.id)), MutableStateFlow(setOf(gate.id))) }
        delay(300)
        watch.cancel()
        assertTrue(checks >= 2) // the deferred first refresh, then the midnight wake's own check
        assertEquals(0, attempts)
    }

    /** A file that can't be read leaves only its own gate out of the refresh scan. */
    @Test fun anUnreadableWindowLeavesOnlyItsGateOutOfTheRefreshScan() = runBlocking {
        val broken = StationIdentity(StationId("chs-broken"), "Broken", "", 0.0, 0.0, StationKind.CanadianCurrent, timezone = "UTC")
        val downloads = OnlineGateDownloads({ id -> listOf(gate, broken).firstOrNull { it.id == id } }, { id ->
            if (id == broken.id) throw java.io.IOException("unreadable") else emptyList()
        }, { _, _, _ -> }, network, saver, { now }, retryDelayMillis = 1,
            axisOnlyCoverage = { listOf(TimeSpan(now.minusSeconds(86400L), now)) }, storedGates = { setOf(broken.id, gate.id) })
        assertEquals(setOf(gate.id), downloads.legacyRefreshes())
    }

    /** CHS data model §4: on Data Saver, a background refresh leaves a gate whose older axis-only download still reaches today. */
    @Test fun dataSaverDefersRefreshingAnAxisOnlyDownloadButOpeningItFetches() = runBlocking {
        var attempts = 0
        saver.value = true
        val legacy = listOf(TimeSpan(now.minusSeconds(86400L), now.plusSeconds(10 * 86400L)))
        val downloads = OnlineGateDownloads({ gate }, { blocks }, { _, _, _ -> attempts++; blocks = listOf(full) },
            network, saver, { now }, retryDelayMillis = 1, axisOnlyCoverage = { legacy })
        downloads.prefetch(listOf(gate.id))
        assertEquals(0, attempts)
        assertTrue(downloads.fetch(gate.id, day))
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
        val downloads = OnlineGateDownloads({ gate }, { blocks }, { _, _, _ ->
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
        val downloads = OnlineGateDownloads({ gate }, { blocks }, { _, _, _ -> throw IwlsException.Transient("retry") },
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

    @Test fun openedGateTakesPriorityOverWaitingPrefetches() = runBlocking {
        val second = gate.copy(id = StationId("second"))
        val opened = gate.copy(id = StationId("opened"))
        val stations = listOf(gate, second, opened).associateBy { it.id }
        val firstStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val openedChecked = CompletableDeferred<Unit>()
        val order = java.util.Collections.synchronizedList(mutableListOf<StationId>())
        val active = java.util.concurrent.atomic.AtomicInteger()
        val downloads = OnlineGateDownloads(stations::get, { id ->
            if (id == opened.id) openedChecked.complete(Unit)
            if (id in order) listOf(full) else emptyList()
        }, { station, _, _ ->
            assertEquals(1, active.incrementAndGet())
            try {
                if (station.id == gate.id) {
                    firstStarted.complete(Unit)
                    release.await()
                }
                order.add(station.id)
            } finally {
                active.decrementAndGet()
            }
        }, network, saver, { now })
        val first = launch { downloads.prefetch(listOf(gate.id)) }
        firstStarted.await()
        val queued = launch { downloads.prefetch(listOf(second.id, opened.id)) }
        val tap = async { downloads.fetch(opened.id, day) }
        withTimeout(5_000) {
            openedChecked.await()
            downloads.weekStates.first { it[opened.id to day] == OnlineDownloadState.DOWNLOADING }
        }
        assertTrue(order.isEmpty())
        release.complete(Unit)
        assertTrue(tap.await())
        joinAll(first, queued)
        assertEquals(listOf(gate.id, opened.id, second.id), order)
    }

    @Test fun invalidGateResponseDoesNotCancelOtherPrefetches() = runBlocking {
        val other = gate.copy(id = StationId("chs-other"))
        val saved = java.util.concurrent.ConcurrentHashMap<StationId, List<TimeSpan>>()
        var invalidAttempts = 0
        val downloads = OnlineGateDownloads({ if (it == gate.id) gate else other }, { saved[it].orEmpty() },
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

    @Test fun incompleteResponseNeverClaimsCoverage() = runBlocking {
        var attempts = 0
        val downloads = service { attempts++; blocks = listOf(full.copy(start = now)) }
        assertFalse(downloads.fetch(gate.id, day))
        assertEquals(OnlineDownloadState.FAILED, downloads.weekStates.value[gate.id to day])
        downloads.reconnected()
        assertFalse(downloads.fetch(gate.id, day))
        assertEquals(1, attempts)
    }
}
