package io.openwaters.slackwater.android.data

import android.content.Context
import io.openwaters.slackwater.android.core.downloads.IwlsOnlineGateSource
import io.openwaters.slackwater.android.core.prediction.TimeSpan
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.core.timeline.TimelineWindow
import io.openwaters.slackwater.android.map.watchDownloadNetwork
import io.openwaters.slackwater.iwls.IwlsException
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class OnlineDownloadState { DOWNLOADING, WAITING_TO_RETRY, FAILED, OFFLINE }

internal class OnlineGateDownloads(
    private val stationFor: suspend (StationId) -> StationIdentity?,
    private val coverage: suspend (StationId) -> List<TimeSpan>,
    private val download: suspend (StationIdentity, Instant, Instant) -> Unit,
    val online: StateFlow<Boolean>,
    val restricted: StateFlow<Boolean>,
    private val clock: () -> Instant = Instant::now,
    private val retryDelayMillis: Long = 60_000,
    /** Runs the retry of a page's fetch that served its week but came back short of its span, after the page has it. */
    private val retries: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val pending = ConcurrentHashMap<Pair<StationId, LocalDate>, CompletableDeferred<Boolean?>>()
    private val retryWake = ConcurrentHashMap<StationId, MutableStateFlow<Long>>()
    /** The one transfer, who waits for it, and which stations pages wait on. See [transferring]. */
    private val transfers = MutableStateFlow(Transfers())
    private val waiting = MutableStateFlow<Set<WaitingWeek>>(emptySet())
    private val sequence = java.util.concurrent.atomic.AtomicLong()
    /** The stations pages wait on, and those queued for the transfer, for tests that order requests against them. */
    internal val pagesWaitOn: Flow<Set<StationId>> = transfers.map { it.demand.keys }.distinctUntilChanged()
    internal val queuedFor: Flow<List<StationId>> = transfers.map { state -> state.queue.map { it.station } }.distinctUntilChanged()
    internal fun queuedWeek(id: StationId, day: LocalDate): Flow<Boolean> =
        combine(transfers, waiting, weekStates) { state, weeks, statuses ->
            val active = state.active
            when {
                active?.station == id && active.day == day -> false
                state.queue.any { it.station == id && it.day == day } -> true
                statuses[id to day] == OnlineDownloadState.FAILED ||
                    statuses[id to day] == OnlineDownloadState.WAITING_TO_RETRY -> false
                else -> weeks.any { it.station == id && it.day == day }
            }
        }.distinctUntilChanged()
    private val prefetchLane = Mutex()
    private val holds = ConcurrentHashMap<StationId, Mutex>()
    private val failedWeeks = ConcurrentHashMap<Pair<StationId, LocalDate>, Failure>()
    private enum class Failure { TRANSIENT, PERMANENT }
    private val refreshedDay = ConcurrentHashMap<StationId, LocalDate>()
    private val mutableStates = MutableStateFlow<Map<Pair<StationId, LocalDate>, OnlineDownloadState>>(emptyMap())
    val weekStates = mutableStates.asStateFlow()

    /**
     * Each gate's known end: the last sample CHS has published, learned from a fetch that came back short of its
     * 30-day span once its retry was spent (scrubber §4.2 at slackwater-ios 8ae73ec). Held in memory only, so a
     * relaunch fetches again rather than trusting an old end.
     */
    private val ends = MutableStateFlow<Map<StationId, Instant>>(emptyMap())
    val knownEnds = ends.asStateFlow()

    /** A short end awaiting its retry. A second fetch that comes back as short, such as Retry now, settles it. */
    private val pendingShorts = ConcurrentHashMap<StationId, Instant>()

    /** The stored block that serves [day]'s week: one covering its whole window, or one reaching the gate's known end. */
    private fun weekBlock(blocks: List<TimeSpan>, id: StationId, day: LocalDate, zone: java.time.ZoneId): TimeSpan? {
        val span = TimelineWindow.online(day, zone, ends.value[id])
        return blocks.firstOrNull { span.start in it && span.end in it }
    }

    /**
     * The last sample of a block that holds [span]'s start but stops before its end, when it is also the last saved
     * sample of all: a later block means a gap, which is no end (scrubber §12.6 at slackwater-ios 8ae73ec).
     */
    private fun shortEnd(blocks: List<TimeSpan>, span: TimelineWindow, day: LocalDate, zone: java.time.ZoneId): Instant? =
        blocks.firstOrNull { span.start in it }?.end
            ?.takeIf { end -> TimelineWindow.online(day, zone, end).end == end && blocks.none { it.end > end } }

    /**
     * Whether saved samples past the gate's [known] end only follow a gap: the run holding [span]'s start still
     * reaches the end, so the weeks it served are still served, and a gap, or a week it can't reach, proves nothing
     * past it. A run that covers [span] whole needs a later block after it to count, since without one it simply grew.
     */
    private fun gapPast(blocks: List<TimeSpan>, known: Instant, span: TimelineWindow) =
        blocks.any { run -> span.start in run && run.end >= known && (span.end !in run || blocks.any { it.end > run.end }) }

    /**
     * After a retry that failed or couldn't run, a known end the saved samples run past follows them: to their own
     * end while they are still short, or away once they aren't. The old end is certainly stale by then, and the saved
     * end is the latest CHS has been seen to publish. Samples past a gap leave it in place.
     */
    private fun followSaved(blocks: List<TimeSpan>, id: StationId, span: TimelineWindow, day: LocalDate, zone: java.time.ZoneId) {
        val known = ends.value[id] ?: return
        if (blocks.none { it.end > known }) return
        val short = shortEnd(blocks, span, day, zone)
        if (short == null && gapPast(blocks, known, span)) return
        ends.update { if (short != null) it + (id to short) else it - id }
        pendingShorts.remove(id)
    }

    private fun status(id: StationId, day: LocalDate, state: OnlineDownloadState?) {
        val key = id to day
        mutableStates.update { if (state == null) it - key else it + (key to state) }
    }

    internal fun reconnected() {
        for ((week, failure) in failedWeeks) {
            if (failure == Failure.TRANSIENT && failedWeeks.remove(week, failure)) {
                mutableStates.update { if (it[week] == OnlineDownloadState.FAILED) it - week else it }
            }
        }
        mutableStates.update { states -> states.filterValues { it != OnlineDownloadState.OFFLINE } }
    }

    /** [SERVED_RETRY]: the week is served, but the fetch came back short of its span and its retry is still owed. */
    private enum class Attempt { COVERED, UNAVAILABLE, RETRY, SERVED_RETRY }

    private class Ticket(val station: StationId, val day: LocalDate, val background: Boolean, val order: Long)
    private class WaitingWeek(val station: StationId, val day: LocalDate)

    private suspend fun <T> withQueuedWeek(id: StationId, day: LocalDate, lane: Mutex, work: suspend () -> T): T {
        val week = WaitingWeek(id, day)
        waiting.update { it + week }
        try {
            return lane.withLock {
                waiting.update { it - week }
                work()
            }
        } finally {
            waiting.update { it - week }
        }
    }

    /**
     * A station pages wait on. [heading] counts pages on their way to the transfer, from their notice until their
     * attempt ends; [joined] counts pages waiting on another request's fetch of the station. [since] orders stations
     * by the page that has waited longest.
     */
    private data class Demand(val heading: Int, val joined: Int, val since: Long)

    private data class Transfers(
        val active: Ticket? = null,
        val queue: List<Ticket> = emptyList(),
        val demand: Map<StationId, Demand> = emptyMap(),
    ) {
        /**
         * Who takes the transfer next, among the requests queued for it. Work a page waits on goes first, ordered by
         * when pages began waiting on its station; background work, which nothing waits on, goes in its turn once no
         * page is on its way. A page still waiting on its station's hold has no ticket yet, so a page queued
         * meanwhile can go first.
         */
        fun next(): Ticket? {
            val urgent = queue.filter { !it.background || it.station in demand }
            if (urgent.isNotEmpty()) return urgent.minWith(compareBy({ demand[it.station]?.since ?: it.order }, { it.order }))
            return queue.firstOrNull()?.takeIf { demand.values.none { it.heading > 0 } }
        }
    }

    /**
     * Runs [block] while a page waits on [id]: [joined] when it waits on another request's fetch, otherwise from
     * the page's notice until its attempt ends. Background work for the station is promoted meanwhile, so a page
     * that waits behind it, on the station's hold or for a shared fetch, doesn't also wait behind unrelated work.
     */
    private suspend fun <T> demanding(id: StationId, joined: Boolean = false, block: suspend () -> T): T {
        val since = sequence.incrementAndGet()
        fun change(by: Int) = transfers.update { state ->
            val old = state.demand[id] ?: Demand(0, 0, since)
            val new = if (joined) old.copy(joined = old.joined + by) else old.copy(heading = old.heading + by)
            state.copy(demand = if (new.heading + new.joined == 0) state.demand - id else state.demand + (id to new))
        }
        change(1)
        try {
            return block()
        } finally {
            change(-1)
        }
    }

    /**
     * Runs [block] holding the one transfer. The request is queued before [queued] announces it, so a page that
     * says it is downloading already counts, however the threads that run the requests are scheduled.
     */
    private suspend fun <T> transferring(
        id: StationId, day: LocalDate, background: Boolean, queued: () -> Unit, block: suspend () -> T,
    ): T {
        val ticket = Ticket(id, day, background, sequence.incrementAndGet())
        transfers.update { it.copy(queue = it.queue + ticket) }
        try {
            queued()
            while (true) {
                val state = transfers.first { it.active == null && it.next() === ticket }
                if (transfers.compareAndSet(state, state.copy(active = ticket, queue = state.queue - ticket))) break
            }
        } catch (failure: Throwable) {
            transfers.update { it.copy(queue = it.queue - ticket) }
            throw failure
        }
        try {
            return block()
        } finally {
            transfers.update { it.copy(active = null) }
        }
    }

    /** How far a block covering today must reach before the daily refresh leaves it alone. */
    private fun refreshedEnough(anchor: Instant) = anchor.plus(TimelineWindow.onlineFetch).minus(Duration.ofHours(12))

    /**
     * Where a fetch anchored at [anchor] reaches when CHS has published its whole span. The slack is a few 15-minute
     * samples, for a response that stops one sample before the requested end; anything shorter came back short.
     */
    private fun fullSpan(anchor: Instant) = anchor.plus(TimelineWindow.onlineFetch).minus(Duration.ofHours(1))

    /**
     * The retry a page's served-but-short fetch still owes, after the usual delay and without holding up the page,
     * which already has its week. A later fetch that settles or replaces the pending end first makes it unnecessary.
     */
    private fun retryServed(station: StationIdentity, day: LocalDate) {
        val id = station.id
        val short = pendingShorts[id] ?: return
        retries.launch {
            delay(retryDelayMillis)
            if (pendingShorts[id] != short) return@launch
            try {
                holds.computeIfAbsent(id) { Mutex() }.withLock {
                    // The page already has its week, so this retry waits behind pages like a prefetch.
                    if (pendingShorts[id] == short) {
                        attempt(station, day, manual = false, refresh = false, last = true, background = true)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A served week's retry is quiet: like the daily refresh, a failure records nothing.
            }
        }
    }

    private suspend fun attempt(
        station: StationIdentity, day: LocalDate, manual: Boolean, refresh: Boolean, last: Boolean, background: Boolean,
    ): Attempt {
        val id = station.id
        val zone = station.currentGateZone()
        val anchor = day.atStartOfDay(zone).toInstant()
        val span = TimelineWindow.fixed(day, zone)
        val saved = coverage(id)
        val covered = weekBlock(saved, id, day, zone)
        val quiet = covered != null && !manual
        // A retry ([last]) fetches while the network allows it: a quiet refresh that came back short has already
        // marked its day refreshed.
        val retrying = last && online.value && !restricted.value
        if (covered != null && !manual && !retrying && (!refresh || restricted.value || !online.value || refreshedDay[id] == day ||
                covered.end >= refreshedEnough(anchor))) {
            if (last) followSaved(saved, id, span, day, zone)
            status(id, day, null)
            return Attempt.COVERED
        }
        if (!online.value) {
            status(id, day, OnlineDownloadState.OFFLINE)
            return if (covered == null) Attempt.UNAVAILABLE else Attempt.COVERED
        }
        if (!manual && covered == null && failedWeeks.containsKey(id to day)) {
            status(id, day, OnlineDownloadState.FAILED)
            return Attempt.UNAVAILABLE
        }
        try {
            transferring(id, day, background, { if (!quiet) status(id, day, OnlineDownloadState.DOWNLOADING) }) {
                if (quiet) refreshedDay[id] = day
                download(station, anchor, clock().atZone(zone).toLocalDate().atStartOfDay(zone).toInstant())
            }
            val blocks = coverage(id)
            // Any saved sample past the known end means CHS has published more, and the end lifts. A block that is
            // still short keeps the old end until its retry settles the new one, so the week stays served meanwhile.
            val known = ends.value[id]
            // A pending short end goes only once samples run past it: a fetch for an earlier week that ends inside the
            // saved data says nothing about where the publication stops.
            fun lift() {
                if (known != null && blocks.any { it.end > known }) ends.update { it - id }
                pendingShorts[id]?.let { short -> if (blocks.any { it.end > short }) pendingShorts.remove(id, short) }
            }
            if (blocks.none { span.start in it && span.end in it }) {
                // The fetch asks for a month ahead of the anchor. A block that holds the window's start but stops
                // before its end came back short; once the retry is spent, its last sample is the known end.
                val short = shortEnd(blocks, span, day, zone)
                if (short == null) {
                    // A gap after the known end leaves the week it serves served.
                    if (known == null || !gapPast(blocks, known, span)) lift()
                    throw IwlsException.Permanent("Downloaded predictions do not cover this week")
                }
                if (!last && known != short && pendingShorts.put(id, short) != short) {
                    if (!quiet) status(id, day, OnlineDownloadState.WAITING_TO_RETRY)
                    return Attempt.RETRY
                }
                ends.update { it + (id to short) }
                pendingShorts.remove(id)
            } else {
                // The week is served, but short is measured against the fetch's span: a block that stops before the
                // month it asked for, with nothing saved past it, is an end once its retry is spent too.
                val served = blocks.first { span.start in it && span.end in it }.end
                when {
                    served >= fullSpan(anchor) -> lift()
                    // Samples past a gap prove nothing, so an end the served block still reaches stays.
                    blocks.any { it.end > served } -> if (known == null || served < known) lift()
                    known == served -> lift()
                    last || pendingShorts.put(id, served) == served -> {
                        ends.update { it + (id to served) }
                        pendingShorts.remove(id)
                    }
                    // A new short end waits for its retry, and the old end, if any, holds until then.
                    else -> {
                        failedWeeks.remove(id to day)
                        status(id, day, null)
                        return Attempt.SERVED_RETRY
                    }
                }
            }
            failedWeeks.remove(id to day)
            status(id, day, null)
            return Attempt.COVERED
        } catch (cancelled: CancellationException) {
            if (quiet) refreshedDay.remove(id, day)
            throw cancelled
        } catch (failure: Exception) {
            // A failed retry leaves its first attempt's short block saved, past the old end.
            if (last) try { followSaved(coverage(id), id, span, day, zone) } catch (_: IOException) {}
            if (quiet) {
                // The week is served. A retry can be quiet after a first attempt that wasn't, so its notice goes too.
                status(id, day, null)
                return Attempt.COVERED
            }
            if (failure !is IwlsException && failure !is IOException) throw failure
            if (last || failure is IwlsException.Permanent) {
                failedWeeks[id to day] = if (failure is IwlsException.Permanent) Failure.PERMANENT else Failure.TRANSIENT
                status(id, day, OnlineDownloadState.FAILED)
                return if (covered == null) Attempt.UNAVAILABLE else Attempt.COVERED
            }
            status(id, day, OnlineDownloadState.WAITING_TO_RETRY)
            return Attempt.RETRY
        }
    }

    private suspend fun request(
        station: StationIdentity, day: LocalDate, manual: Boolean = false,
        refresh: Boolean = false, background: Boolean = false,
    ): Boolean {
        val id = station.id
        val wake = retryWake.computeIfAbsent(id) { MutableStateFlow(0L) }
        if (manual) wake.update { it + 1 }
        val key = id to day
        val hold = holds.computeIfAbsent(id) { Mutex() }
        while (true) {
            val generation = wake.value
            val completion = CompletableDeferred<Boolean?>()
            var active: CompletableDeferred<Boolean?>? = null
            var result: Boolean? = null
            var waiting = false
            // A page counts from its notice, before it waits on the station's hold, until its attempt ends.
            suspend fun held(last: Boolean): Attempt {
                suspend fun run() = withQueuedWeek(id, day, hold) {
                    attempt(station, day, manual, refresh, last, background)
                }
                return if (background) run() else demanding(id) {
                    if (!last && !refresh && hold.isLocked) status(id, day, OnlineDownloadState.DOWNLOADING)
                    run()
                }
            }
            suspend fun firstAttempt(): Attempt? {
                active = pending.putIfAbsent(key, completion)
                if (active != null) return null
                return held(last = false)
            }
            try {
                // Background candidates claim their week only after admission. A tap can
                // claim a week further down the queue while the current transfer finishes.
                val first = if (background) withQueuedWeek(id, day, prefetchLane) { firstAttempt() } else firstAttempt()
                if (first == null) {
                    val shared = requireNotNull(active)
                    val joined = if (background) shared.await() else demanding(id, joined = true) { shared.await() }
                    if (joined != null && (!manual || joined)) return joined
                    continue
                }
                suspend fun retry() = held(last = true)
                if (first == Attempt.SERVED_RETRY) {
                    // The week is served now. Anyone asking for it meanwhile has it at once, and a manual fetch makes
                    // its own attempt rather than joining this one.
                    result = true
                    completion.complete(true)
                    pending.remove(key, completion)
                    // A page waits on its fetch, so its retry runs behind it. Prefetches and refreshes, which nothing
                    // waits on, keep theirs in their own lane and job.
                    if (!background && !refresh) {
                        retryServed(station, day)
                        return true
                    }
                    val short = pendingShorts[id]
                    waiting = true
                    delay(retryDelayMillis)
                    waiting = false
                    // Another fetch may have settled or replaced the pending end meanwhile; otherwise the retry is owed.
                    if (short != null && pendingShorts[id] == short) {
                        // Checked again inside the lock: a manual fetch can settle the end while this waits its turn.
                        // The week is served, so like a page's own retry this one waits behind pages.
                        suspend fun owed() = hold.withLock {
                            if (pendingShorts[id] == short) attempt(station, day, manual, refresh, last = true, background = true)
                        }
                        try {
                            if (background) prefetchLane.withLock { owed() } else owed()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // A served week's retry is quiet: like the daily refresh, a failure records nothing.
                        }
                    }
                    return true
                }
                val final = if (first != Attempt.RETRY) first else {
                    waiting = true
                    val woken = withTimeoutOrNull(retryDelayMillis) { wake.first { it != generation } } != null
                    waiting = false
                    if (woken) {
                        result = false
                        return false
                    }
                    if (background) withQueuedWeek(id, day, prefetchLane) { retry() } else retry()
                }
                result = final == Attempt.COVERED
                return result
            } catch (cancelled: CancellationException) {
                if (pending[key] === completion) status(id, day, null)
                // Leaving during the retry's wait leaves the day's refresh to run again, so the retry isn't lost.
                if (waiting) refreshedDay.remove(id, day)
                throw cancelled
            } catch (failure: Exception) {
                failedWeeks[id to day] = when (failure) {
                    is IllegalArgumentException, is org.json.JSONException -> Failure.PERMANENT
                    else -> Failure.TRANSIENT
                }
                status(id, day, OnlineDownloadState.FAILED)
                result = false
                return false
            } finally {
                if (pending.remove(key, completion)) completion.complete(result)
            }
        }
    }

    suspend fun fetch(id: StationId, day: LocalDate, manual: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val station = stationFor(id) ?: return@withContext false
        request(station, day, manual)
    }

    suspend fun refreshIfStale(id: StationId, day: LocalDate) = withContext(Dispatchers.IO) {
        stationFor(id)?.let { request(it, day, refresh = true) }
    }

    suspend fun prefetch(ids: Collection<StationId>): Duration = withContext(Dispatchers.IO) {
        val stations = ids.mapNotNull { stationFor(it) }
        val now = clock()
        val nextDay = stations.minOfOrNull { station ->
            val local = now.atZone(station.currentGateZone())
            local.toLocalDate().plusDays(1).atStartOfDay(local.zone).toInstant()
        } ?: now.plus(Duration.ofDays(1))
        coroutineScope {
            for (station in stations) launch {
                val day = now.atZone(station.currentGateZone()).toLocalDate()
                request(station, day, refresh = true, background = true)
            }
        }
        Duration.between(clock(), nextDay)
    }

    suspend fun prefetchWhileStarted(candidates: Flow<Set<StationId>>) = coroutineScope {
        val jobs = mutableMapOf<StationId, Job>()
        candidates.distinctUntilChanged().collect { ids ->
            for (removed in jobs.keys.toSet() - ids) jobs.remove(removed)?.cancel()
            for (id in ids - jobs.keys) {
                jobs[id] = launch {
                    while (isActive) {
                        val limited = restricted.value
                        val untilTomorrow = prefetch(listOf(id)).toMillis().coerceAtLeast(1)
                        withTimeoutOrNull(untilTomorrow) { restricted.first { it != limited } }
                    }
                }
            }
        }
    }

    companion object {
        private var shared: OnlineGateDownloads? = null

        @Synchronized
        fun get(context: Context): OnlineGateDownloads {
            shared?.let { return it }
            val app = context.applicationContext
            val catalog = BundledStationCatalog(app.assets)
            val gates = BundledCurrentGates(app.assets)
            val store = OnlineWindowStore(ModelStore.get(app))
            val source = IwlsOnlineGateSource(app.cacheDir)
            val online = MutableStateFlow(false)
            val restricted = MutableStateFlow(false)
            val service = OnlineGateDownloads({ id ->
                if (gates[id]?.online == true) (catalog.resolve(id) as? StationResolution.Live)?.identity else null
            }, store::coverage, { station, anchor, today ->
                val result = source.fetch(station, anchor)
                store.save(station.id, OnlineWindowBlock(result.points, result.floodDirection, result.ebbDirection), today)
            }, online, restricted)
            watchDownloadNetwork(app, preserveHandoffs = true) { available, limited, _ ->
                restricted.value = limited
                if (available && !online.value) service.reconnected()
                online.value = available
            }
            return service.also { shared = it }
        }
    }
}
