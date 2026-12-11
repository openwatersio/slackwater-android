package io.openwaters.slackwater.android.core.map

import com.google.gson.JsonParser
import io.openwaters.slackwater.*
import io.openwaters.slackwater.android.core.station.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.Instant

class MapPinStateTest {
    // iOS CurveDrawing.speedCoreStops: clear under 0.5 kn, yellow fading in to 3 kn, then the absolute ramp.
    @Test fun speedThreadFadesInThenFollowsTheRamp() {
        assertEquals(0, speedThreadArgb(0.3) ushr 24)
        assertEquals(0xF5C96B, speedThreadArgb(-1.75) and 0xFFFFFF)
        assertEquals(128, speedThreadArgb(-1.75) ushr 24)
        assertEquals(0xFFF5C96B.toInt(), speedThreadArgb(3.0))
        assertEquals(0xFFE8763C.toInt(), speedThreadArgb(8.0))
        assertEquals(0xFFC93A32.toInt(), speedThreadArgb(-20.0))
    }

    private val now = Instant.ofEpochSecond(1_785_000_000)

    @Test fun measuredTideFloorsDecideWhenTheExactSearchRuns() {
        fun state(delta: Double, proxy: Double): String {
            return tidePinState(now, false, proxy, { start, end, step ->
                assertEquals(now, start)
                assertEquals(now.plusSeconds(1800), end)
                assertEquals(1800.0, step, 0.0)
                listOf(TidePoint(start, 0.0), TidePoint(end, delta))
            }, { start, end ->
                assertEquals(now.plusSeconds(108000), end)
                listOf(TideExtreme(start, 1.0, ExtremeKind.HIGH), TideExtreme(end, 0.0, ExtremeKind.LOW))
            }, { error("No low-zoom reading") }).state
        }
        assertEquals("rising", state(0.01, 25.0))
        assertEquals("falling", state(0.00999, 1.0))
        assertEquals("falling", state(0.01, 25.01))
        assertEquals("falling", state(1.0, 0.0))
        assertEquals(15.0411, tideRangeProxy(mapOf("K1" to 1.0, "UNKNOWN" to 10.0)), 0.0)
        assertEquals(MapPinState(), tidePinState(now, true, 0.0, { _, _, _ -> error("subordinate") },
            { _, _ -> emptyList() }, { error("no reading") }))
    }

    @Test fun victoriaHybridFollowsTheNextTurnAcrossThePinnedLunarMonthProbes() {
        val file = File(System.getProperty("predictionFixtures"), "prediction-victoria.json")
        val constants = file.reader().use { JsonParser.parseReader(it).asJsonObject["constituents"].asJsonArray }
            .map { element ->
                val row = element.asJsonObject
                HarmonicConstituent(row["name"].asString, row["amplitude"].asDouble, row["phase"].asDouble)
            }
        val station = Station(constants)
        val proxy = tideRangeProxy(constants.associate { it.name to it.amplitude })
        for ((day, minutes) in listOf(0 to 0, 7 to 11, 13 to 23, 20 to 37, 27 to 49)) {
            for (hour in listOf(0, 6, 12, 18)) {
                val time = now.plusSeconds(day * 86400L + hour * 3600L + minutes * 60)
                val next = station.extremes(time, time.plusSeconds(108000)).first { it.time > time }
                val state = tidePinState(time, false, proxy, station::heights, station::extremes, Double::toString)
                assertEquals("at $time", if (next.kind == ExtremeKind.HIGH) "rising" else "falling", state.state)
            }
        }
    }

    @Test fun gaugeNeedsOpposingBracketingTurnsConsistentWithTheTone() {
        fun state(nextKind: ExtremeKind) = tidePinState(now, true, 1.0, { start, end, _ ->
            listOf(TidePoint(start, 1.5), TidePoint(end, 2.0))
        }, { start, end -> listOf(TideExtreme(start, 1.0, ExtremeKind.LOW), TideExtreme(end, 3.0, nextKind)) },
            { "$it m" })
        assertEquals(MapPinState("rising", "1.5 m", gauge = 2), state(ExtremeKind.HIGH))
        assertNull(state(ExtremeKind.LOW).gauge)
    }

    /** Current charts §2 and §6.1: a pin reads the full vector, and is green only at a true zero. */
    @Test fun aHarmonicPinReadsItsFullVector() {
        fun pin(signed: Double, magnitude: Double, set: Double?) =
            currentPinState(signed, 355.0, 155.0, true, magnitude, set) { "$it kn" }
        // At the major axis's crossing, 0.4 kn still runs across the channel.
        val crossing = pin(0.0, 0.4, 245.0)
        assertEquals(currentPinState(0.4, 355.0, 155.0, true) { "$it kn" }.state, crossing.state)
        assertEquals("0.4 kn", crossing.reading)
        assertEquals(245.0, crossing.bearing)
        // Full speed sets the colour whatever the axis says, and the set the arrow. Above the ramp's 3 kn floor, so
        // the axis's 4 kn and the vector's 8 kn colour differently.
        assertEquals(pin(4.0, 8.0, 300.0).state, currentPinState(8.0, 355.0, 155.0, true) { "$it kn" }.state)
        assertNotEquals(pin(4.0, 8.0, 300.0).state, currentPinState(4.0, 355.0, 155.0, true) { "$it kn" }.state)
        assertEquals(300.0, pin(-1.0, 3.0, 300.0).bearing)
        // Without a known set, the published bearing for the speed's sign.
        assertEquals(155.0, pin(-1.0, 3.0, null).bearing)
        assertEquals(MapPinState("#88b868", "0.0 kn", null), pin(0.0, 0.0, null))
    }

    @Test fun majorAxisColorAndDoddVectorKeepTheirDistinctSlackBehavior() {
        fun pin(speed: Double?) = currentPinState(speed, 355.0, 155.0, true) { "$it kn" }
        assertEquals(MapPinState(), pin(null))
        // A true zero is slack: the go colour and no arrow, since there is no set.
        assertEquals(MapPinState("#88b868", "0.0 kn", null), pin(0.0))
        assertEquals("#f8d997", pin(0.01).state)
        assertEquals("#ef9f77", pin(-8.0).state)
        assertEquals(pin(-6.0).state, pin(6.0).state)
        // A fitted Dodd's one-axis samples take the published bearing for their sign.
        fun axis(speed: Double) = listOf(CurrentPoint(now, speed))
        assertEquals(CurrentVector(6.0, 155.0), doddMapVector(axis(-6.0), 355.0, 155.0, now))
        assertEquals(CurrentVector(6.0, 355.0), doddMapVector(axis(6.0), 355.0, 155.0, now))
        assertNull(doddMapVector(axis(0.0), 355.0, 155.0, now))
        assertNull(doddMapVector(emptyList(), 355.0, 155.0, now))
        assertNull(doddMapVector(axis(6.0), null, null, now))
    }

    /** CHS data model §6: the Dodd arrow follows the downloaded full vector, and a patch omits an anchor without a set. */
    @Test fun doddFollowsTheDownloadedSetAndAPatchOmitsAnUnknownOne() {
        // A downloaded 3 kn setting 340°, its share on the 355° flood axis.
        val downloaded = listOf(CurrentPoint(now, 3.0 * kotlin.math.cos(15 * kotlin.math.PI / 180), 3.0, 340.0))
        assertEquals(340.0, doddMapVector(downloaded, 355.0, 155.0, now)!!.directionDegrees!!, 1e-9)
        assertEquals(3.0, doddMapVector(downloaded, 355.0, 155.0, now)!!.magnitudeKnots, 1e-9)
        assertEquals(downloaded.single().speedKnots, patchAnchorSpeed(downloaded, now)!!, 0.0)
        // A measured speed with no direction draws no arrow, and its patch is left out.
        val unknown = listOf(CurrentPoint(now, 0.0, 2.0, null, magnitudeIsKnown = true))
        assertNull(doddMapVector(unknown, 355.0, 155.0, now))
        assertNull(patchAnchorSpeed(unknown, now))
        // Calm water keeps its patch at zero; a fitted anchor keeps its axis share, near zero or with no bearings.
        assertEquals(0.0, patchAnchorSpeed(listOf(CurrentPoint(now, 0.0)), now)!!, 0.0)
        assertEquals(-1.5, patchAnchorSpeed(listOf(CurrentPoint(now, -1.5)), now)!!, 0.0)
        assertEquals(3e-10, patchAnchorSpeed(listOf(CurrentPoint(now, 3e-10, 3e-10, 20.0)), now)!!, 0.0)
        // Between a known set and a bearingless speed, the patch is left out too.
        val later = now.plusSeconds(900)
        val mixed = listOf(CurrentPoint(now, 2.0, 2.0, 355.0), CurrentPoint(later, 0.0, 2.0, null, magnitudeIsKnown = true))
        assertNull(patchAnchorSpeed(mixed, now.plusSeconds(450)))
        assertNull(doddMapVector(mixed, 355.0, 155.0, now.plusSeconds(450)))
    }

    /** Dodd's bearings are not reciprocal, so across a reversal its arrow turns through the vectors, as iOS draws it. */
    @Test fun doddsArrowTurnsThroughAReversal() {
        val later = now.plusSeconds(900)
        val reversal = listOf(CurrentPoint(now, 1.0, 1.0, 355.0),
            CurrentPoint(later, 1.0 * kotlin.math.cos(160 * kotlin.math.PI / 180), 1.0, 155.0))
        assertEquals(355.0, doddMapVector(reversal, 355.0, 155.0, now)!!.directionDegrees!!, 1e-9)
        assertEquals(75.0, doddMapVector(reversal, 355.0, 155.0, now.plusSeconds(450))!!.directionDegrees!!, 1e-6)
        assertEquals(155.0, doddMapVector(reversal, 355.0, 155.0, later)!!.directionDegrees!!, 1e-9)
    }

    @Test fun subordinateSpeedsReuseReferenceEventsAndMatchTheEngineCurve() {
        val reference = CurrentStation(listOf(HarmonicConstituent("M2", 2.359, 165.5)))
        val station = SubordinateCurrentStation(reference, 120.0, -180.0, 240.0, -300.0, 0.9, 1.1)
        val cache = ReferenceCurrentEvents()
        val bucket = Instant.ofEpochSecond(now.epochSecond / 1800 * 1800)
        var loads = 0
        for (delta in listOf(0L, 300, 1200, 1800)) {
            val time = bucket.plusSeconds(delta)
            val events = cache.events(StationId("ref"), time) { start, end ->
                loads++
                reference.events(start, end)
            }
            val exact = station.speeds(time, time.plusSeconds(1), 1.0).first().speedKnots
            assertEquals(exact, subordinateCurrentSpeed(time, events, station)!!, 0.002)
        }
        assertEquals(2, loads)
        assertNull(subordinateCurrentSpeed(now, emptyList(), station))
    }

    @Test fun subordinateLullsTakeTheirPhaseOffsetsAndLeaveSlackPhasesToMaxima() {
        // A strong quarter-diurnal overtide weakens one flood or ebb per tide without reversing it.
        val start = Instant.ofEpochSecond(now.epochSecond / 1800 * 1800)
        val kinds = mutableSetOf<CurrentEventKind>()
        for (overtidePhase in listOf(0.0, 180.0)) {
            val reference = CurrentStation(listOf(HarmonicConstituent("M2", 1.0, 0.0), HarmonicConstituent("M4", 0.5, overtidePhase)))
            val station = SubordinateCurrentStation(reference, 120.0, -900.0, 600.0, -300.0, 0.9, 1.1)
            kinds += reference.events(start, start.plusSeconds(86_400)).map { it.kind }
            val cache = ReferenceCurrentEvents()
            for (minutes in 0L until 24 * 60 step 20) {
                val time = start.plusSeconds(minutes * 60)
                val events = cache.events(StationId("ref"), time, reference::events)
                val engine = station.speeds(time, time, 1.0).single().speedKnots
                assertEquals("$overtidePhase at $time", engine, subordinateCurrentSpeed(time, events, station)!!, 0.002)
            }
        }
        assertTrue(CurrentEventKind.MIN_FLOOD in kinds && CurrentEventKind.MIN_EBB in kinds)
    }

    @Test fun shippedSubordinatesMatchTheEngineAcrossAFullCycleAndBucketBoundaries() {
        val file = File(System.getProperty("mapStationIndex")).resolveSibling("currents.json")
        val rows = file.reader().use { JsonParser.parseReader(it).asJsonArray }
            .associate { it.asJsonObject["id"].asString to it.asJsonObject }
        // Mixed Atlantic and Pacific references, including the largest shipped time correction.
        for (id in listOf("noaa/ACT5176", "noaa/PCT5756", "noaa/ACT7311", "noaa/ACT3196", "noaa/ACT3366", "noaa/PCT5861")) {
            val row = rows.getValue(id)
            val referenceId = row["reference"].asString
            val (reference, axis) = shippedReference(rows.getValue(referenceId))
            val station = shippedSubordinate(row, reference)
            val cache = ReferenceCurrentEvents()
            for (hours in 0 until 24 step 3) {
                for (seconds in listOf(-1, 0, 1)) {
                    val time = Instant.ofEpochSecond(now.epochSecond / 1800 * 1800 + hours * 3600 + seconds)
                    val events = cache.events(StationId(referenceId), time, axis::events)
                    val engine = station.speeds(time, time, 1.0).single().speedKnots
                    assertEquals("$id at $time", engine, subordinateCurrentSpeed(time, events, station)!!, 0.002)
                }
            }
        }
    }

    /**
     * Current predictions §4: a subordinate's slacks are its reference's major-axis crossings moved by the published
     * offsets, even where the reference still runs across its axis. The cross-flow at Chesapeake Bay Entrance drops this
     * crossing from its own events, so a pin built on them read 0.4 kn at the subordinate's predicted slack.
     */
    @Test fun subordinatePinsKeepSlacksTheirReferenceCrossesWithCrossFlow() {
        val file = File(System.getProperty("mapStationIndex")).resolveSibling("currents.json")
        val rows = file.reader().use { JsonParser.parseReader(it).asJsonArray }
            .associate { it.asJsonObject["id"].asString to it.asJsonObject }
        val row = rows.getValue("noaa/ACT5176")
        val (reference, axis) = shippedReference(rows.getValue(row["reference"].asString))
        val station = shippedSubordinate(row, reference)
        val slack = station.events(Instant.parse("2026-07-15T03:40:00Z"), Instant.parse("2026-07-15T04:00:00Z"))
            .single { it.kind == CurrentEventKind.SLACK }.time
        assertEquals(0.0, station.speeds(slack, slack, 1.0).first().speedKnots, 1e-6)
        // At the engine's slack instant the pin reads a true zero, which is what turns it green.
        val events = ReferenceCurrentEvents().events(StationId("noaa/cb0102"), slack, axis::events)
        assertEquals(0.0, subordinateCurrentSpeed(slack, events, station)!!, 0.0)
        for (seconds in listOf(-1800L, -1L, 1L, 1800L)) {
            val time = slack.plusSeconds(seconds)
            val events = ReferenceCurrentEvents().events(StationId("noaa/cb0102"), time, axis::events)
            assertEquals("at $time", station.speeds(time, time, 1.0).first().speedKnots,
                subordinateCurrentSpeed(time, events, station)!!, 0.002)
        }
        val crossFlowEvents = ReferenceCurrentEvents().events(StationId("noaa/cb0102"), slack, reference::events)
        assertTrue(kotlin.math.abs(subordinateCurrentSpeed(slack, crossFlowEvents, station)!!) > 0.1)
    }

    /**
     * Every shipped subordinate reduces to the engine's own events over thirty days: the pin reads each event's speed at its
     * instant and the engine's half-cosine between them, so it neither drops nor adds an event.
     */
    @Test fun everyShippedSubordinateReducesToTheEngineEvents() {
        val file = File(System.getProperty("mapStationIndex")).resolveSibling("currents.json")
        val rows = file.reader().use { JsonParser.parseReader(it).asJsonArray }
            .associate { it.asJsonObject["id"].asString to it.asJsonObject }
        val from = Instant.parse("2026-07-15T00:00:00Z")
        val to = from.plusSeconds(30 * 86400)
        val references = mutableMapOf<String, Pair<CurrentStation, List<CurrentEvent>>>()
        var checked = 0
        for ((id, row) in rows) {
            val referenceId = row["reference"]?.takeUnless { it.isJsonNull }?.asString ?: continue
            val (reference, axisEvents) = references.getOrPut(referenceId) {
                val (full, axis) = shippedReference(rows.getValue(referenceId))
                full to axis.events(from.minusSeconds(24 * 3600), to.plusSeconds(24 * 3600))
            }
            val station = shippedSubordinate(row, reference)
            val events = station.events(from, to)
            assertTrue("$id has ${events.size} events", events.size >= 60)
            for (event in events) {
                assertEquals("$id at ${event.time}", event.speedKnots, subordinateCurrentSpeed(event.time, axisEvents, station)!!, 1e-9)
            }
            for ((left, right) in events.zipWithNext()) {
                val middle = left.time.plus(java.time.Duration.between(left.time, right.time).dividedBy(2))
                val fraction = java.time.Duration.between(left.time, middle).toNanos().toDouble() /
                    java.time.Duration.between(left.time, right.time).toNanos()
                val engine = left.speedKnots + (right.speedKnots - left.speedKnots) * (1 - kotlin.math.cos(kotlin.math.PI * fraction)) / 2
                assertEquals("$id at $middle", engine, subordinateCurrentSpeed(middle, axisEvents, station)!!, 1e-9)
            }
            checked++
        }
        assertTrue("checked $checked", checked > 1000)
    }

    /** The full reference the engine predicts from, and the major-axis twin a pin takes its events from. */
    private fun shippedReference(source: com.google.gson.JsonObject): Pair<CurrentStation, CurrentStation> {
        fun constants(key: String) = source[key].asJsonArray.map {
            val c = it.asJsonObject
            HarmonicConstituent(c["name"].asString, c["amplitude"].asDouble, c["phase"].asDouble)
        }
        fun optional(key: String) = source[key]?.takeUnless { it.isJsonNull }?.asDouble
        val major = constants("constituents")
        val flood = optional("floodDirection")
        val ebb = optional("ebbDirection")
        val offset = source["meanFlow"].asDouble
        val minor = source["minorConstituents"]?.takeUnless { it.isJsonNull }?.let { constants("minorConstituents") }
        return CurrentStation(major, flood, ebb, offset, minor, optional("minorMeanFlow") ?: 0.0, optional("azimuth")) to
            CurrentStation(major, flood, ebb, offset)
    }

    private fun shippedSubordinate(row: com.google.gson.JsonObject, reference: CurrentStation) =
        SubordinateCurrentStation(reference, row["slackBeforeFloodOffset"].asDouble,
            row["slackBeforeEbbOffset"].asDouble, row["floodTimeOffset"].asDouble, row["ebbTimeOffset"].asDouble,
            row["floodSpeedRatio"].asDouble, row["ebbSpeedRatio"].asDouble)

    @Test fun realStationDensityStaysBoundedAndHarbourRetainsDetail() {
        val candidates = bundledPinCandidates()
        val coast = PinBox(25.0, -95.0, 45.0, -66.0)
        val counts = listOf(3.0, 5.0, 7.0).map { visibleStations(coast, it, candidates).size }
        assertTrue("coast $counts", counts.all { it in 1..<900 })
        assertEquals(counts.sorted(), counts)
        val harbour = PinBox(32.70, -80.05, 32.87, -79.83)
        val kept = visibleStations(harbour, 12.5, candidates).size
        val inBox = visibleStations(harbour, 12.5, candidates, decimate = false).size
        assertTrue("harbour $kept / $inBox", kept > inBox * 0.8)
        println("Coast z3/5/7 = $counts, harbour z12.5 = $kept/$inBox")
    }

    @Test fun frippsInletPinOffersBothStationsAndHighlightsTheChosenOne() {
        val candidates = bundledPinCandidates()
        val stations = StationIdentityIndex(candidates.map { it.station }, emptyMap())
        val ids = setOf(StationId("noaa/8668498"), StationId("current:noaa/ACT7171"))
        val box = PinBox(32.3399, -80.4651, 32.3401, -80.4649)
        for (zoom in listOf(12.5, 22.0)) {
            val pin = visibleStations(box, zoom, candidates).single().station
            assertEquals(ids, stations.mapStationsAt(pin).map { it.id }.toSet())
            for (id in ids) {
                assertEquals(id, visibleStations(box, zoom, candidates, pinned = id).single().station.id)
            }
        }
    }

    @Test fun catalogRoundingDoesNotHideStationsAtTheSameSpot() {
        val candidates = bundledPinCandidates()
        val index = StationIdentityIndex(candidates.map { it.station }, emptyMap())
        val boxes = listOf(
            PinBox(40.3649, -73.9751, 40.3651, -73.9749) to setOf("noaa/8531804", "current:noaa/ACT3886"),
            PinBox(57.4499, -135.0334, 57.4501, -135.0332) to setOf("noaa/TWC1785", "current:noaa/PCT4316"),
        )
        for ((box, ids) in boxes) {
            val pin = visibleStations(box, 22.0, candidates).single().station
            assertEquals(ids, index.mapStationsAt(pin).map { it.id.value }.toSet())
            for (id in ids) {
                assertEquals(id, visibleStations(box, 22.0, candidates, pinned = StationId(id)).single().station.id.value)
            }
        }
    }

    private fun bundledPinCandidates(): List<PinCandidate> {
        val index = File(System.getProperty("mapStationIndex")).reader().use { JsonParser.parseReader(it).asJsonObject }
        return listOf("tides" to StationKind.Tide, "currents" to StationKind.Current).flatMap { (key, kind) ->
            index[key].asJsonArray.map {
                val row = it.asJsonObject
                val id = row["id"].asString
                PinCandidate(StationIdentity(StationId(if (kind == StationKind.Current) "current:$id" else id), row["name"].asString, "",
                    row["latitude"].asDouble, row["longitude"].asDouble, kind), 0.0)
            }
        }
    }

    @Test fun wrappedCameraCoverageAndRankedGridPreserveTheSelectedStation() {
        val crossing = PinBox(-5.0, 175.0, 5.0, -175.0)
        assertFalse(PinBox(-10.0, -179.0, 10.0, 179.0).covers(crossing))
        assertTrue(crossing.padded().covers(crossing))
        assertTrue(crossing.contains(0.0, -179.0))
        assertFalse(crossing.contains(0.0, 0.0))
        assertTrue(PinBox(-80.0, -175.0, 80.0, 175.0).padded().covers(crossing))
        fun candidate(id: String, lon: Double, rank: Double) = PinCandidate(
            StationIdentity(StationId(id), id, "", 0.0, lon, StationKind.Tide), rank)
        val ref = candidate("ref", 178.0, pinRank(false, 1.0))
        val sub = candidate("sub", 178.0001, pinRank(true, 10.0))
        val outside = candidate("out", 0.0, 0.0)
        val rows = listOf(sub, outside, ref)
        assertEquals(listOf(ref), visibleStations(crossing, 5.0, rows))
        assertEquals(listOf(ref, sub), visibleStations(crossing, 5.0, rows, sub.station.id))
        assertEquals(listOf(sub, ref), visibleStations(crossing, 5.0, rows, decimate = false))
    }
}
