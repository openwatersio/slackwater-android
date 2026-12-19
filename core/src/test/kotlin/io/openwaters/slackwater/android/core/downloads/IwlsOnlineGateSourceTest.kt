package io.openwaters.slackwater.android.core.downloads

import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.station.currentGateZone
import io.openwaters.slackwater.iwls.IwlsException
import io.openwaters.slackwater.iwls.IwlsFetch
import io.openwaters.slackwater.iwls.IwlsResponse
import io.openwaters.slackwater.iwls.IwlsTransport
import java.net.URL
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IwlsOnlineGateSourceTest {
    @get:Rule val folder = TemporaryFolder()

    private val gate = StationIdentity(StationId("sechelt"), "Sechelt Rapids", "BC", 49.738333, -123.898333,
        StationKind.CanadianCurrent, timezone = "America/Vancouver")
    private val id = "63aef40a6a2b9417c0350313"
    private val stations = """[{"id":"$id","officialName":"Sechelt Rapids","latitude":49.738333,"longitude":-123.898333,"timeSeries":[{"code":"wcsp1"},{"code":"wcdp1"}]}]"""
    private val anchor = Instant.parse("2026-08-22T21:00:00Z")
    private val first = Instant.parse("2026-08-22T00:00:00Z")

    @Test fun keepsFullVectorsAndBearinglessSpeeds() = runBlocking {
        // Sechelt's recorded IWLS flood-to-ebb transition, with one direction removed, one set 15° off the axis and
        // two a degree off its bearings.
        val speeds = listOf(3.895, 2.922, 1.971, 1.083, 0.29, 0.379, 0.0)
        val directions = listOf(135, 135, null, 150, 134, 314, null)
        val end = Instant.parse("2026-09-21T07:00:00Z")
        val plan = IwlsFetch.chunkPlan(32.0, end)
        val calls = mutableListOf<URL>()
        val source = IwlsOnlineGateSource(folder.root, IwlsTransport { url ->
            calls += url
            val body = when {
                url.path.endsWith("/stations") -> stations
                url.path.endsWith("/metadata") -> """{"floodDirection":135,"ebbDirection":315}"""
                else -> {
                    val code = if (url.query.startsWith("time-series-code=wcsp1&")) "wcsp1" else "wcdp1"
                    val chunk = plan.single { IwlsFetch.dataUrl(code, id, it).toString() == url.toString() }
                    val values = if (code == "wcsp1") speeds else directions
                    values.mapIndexedNotNull { i, v ->
                        val time = first.plusSeconds(900L * i)
                        if (v == null || time !in chunk.start..chunk.end) null else """{"eventDate":"$time","value":$v}"""
                    }.joinToString(",", "[", "]")
                }
            }
            IwlsResponse(200, body, null)
        })
        val fetched = source.fetch(gate, anchor)
        assertEquals(plan.flatMap { listOf(IwlsFetch.dataUrl("wcsp1", id, it), IwlsFetch.dataUrl("wcdp1", id, it)) }
            .map { it.toString() }, calls.drop(2).map { it.toString() })
        assertEquals(135.0, fetched.floodDirection, 0.0)
        assertEquals(315.0, fetched.ebbDirection, 0.0)
        // CHS data model §4: every measured instant is kept, with its full speed and direction beside the axis value.
        assertEquals((0..6).map { first.plus(Duration.ofMinutes(15L * it)) }, fetched.points.map { it.time })
        assertEquals(3.895, fetched.points.first().speedKnots, 1e-10)
        assertEquals(3.895, fetched.points.first().magnitudeKnots, 1e-10)
        assertEquals(135.0, fetched.points.first().directionDegrees!!, 0.0)
        assertEquals(-0.379, fetched.points[5].speedKnots, 1e-10)
        assertEquals(0.379, fetched.points[5].magnitudeKnots, 1e-10)
        assertEquals(315.0, fetched.points[5].directionDegrees!!, 0.0)
        // A measured calm without a direction is still a measured sample, never one saved before vectors were kept.
        assertEquals(io.openwaters.slackwater.CurrentPoint(first.plus(Duration.ofMinutes(90)), 0.0, 0.0, null, magnitudeIsKnown = true),
            fetched.points[6])
        // A set a degree off a bearing reads along it; one further off keeps its set and projects onto the axis.
        assertEquals(0.29, fetched.points[4].speedKnots, 1e-10)
        assertEquals(135.0, fetched.points[4].directionDegrees!!, 0.0)
        assertEquals(1.083 * kotlin.math.cos(15 * kotlin.math.PI / 180), fetched.points[3].speedKnots, 1e-10)
        assertEquals(150.0, fetched.points[3].directionDegrees!!, 0.0)
        // The instant without a direction keeps its measured speed, with direction unknown and an axis estimate
        // between its neighbours, clamped to that speed.
        val unknown = fetched.points[2]
        assertEquals(1.971, unknown.magnitudeKnots, 1e-10)
        assertNull(unknown.directionDegrees)
        assertTrue(unknown.magnitudeIsKnown)
        // Its neighbours interpolate to 1.984 kn on the axis, more than its own 1.971 kn, so the estimate is clamped.
        assertEquals(1.971, unknown.speedKnots, 1e-10)
    }

    @Test fun invalidOrMissingGateTimezoneUsesUtcAcrossDevices() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            for (timezone in listOf(null, "Invalid/Zone")) {
                assertEquals(ZoneOffset.UTC, gate.copy(timezone = timezone).currentGateZone())
            }
            assertEquals(ZoneId.of("America/Vancouver"), gate.currentGateZone())
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test fun missingEbbDirectionStopsBeforeSeriesFetch() {
        val source = IwlsOnlineGateSource(folder.root, IwlsTransport { url ->
            val body = when {
                url.path.endsWith("/stations") -> stations
                url.path.endsWith("/metadata") -> """{"floodDirection":135}"""
                else -> error("Unexpected series request: $url")
            }
            IwlsResponse(200, body, null)
        })
        assertThrows(IwlsException.Permanent::class.java) { runBlocking { source.fetch(gate, anchor) } }
    }

    @Test fun bothFreshSeriesMustReachTheSameEndWithoutAGap() {
        val samples = (0L..3L).map { io.openwaters.slackwater.HarmonicSample(first.plusSeconds(it * 900), 1.0) }
        assertEquals(samples.last().time, matchedEnd(first, samples, samples))
        for (i in samples.indices) {
            val incomplete = samples.filterIndexed { index, _ -> index != i }
            assertNull(matchedEnd(first, samples, incomplete))
            assertNull(matchedEnd(first, incomplete, samples))
        }
    }

    @Test fun retryReadsTheTailAgainAndRejectsALaterDirectionOnlySample() = runBlocking {
        val start = Instant.parse("2026-08-20T07:00:00Z")
        val end = start.plusSeconds(900)
        val plan = IwlsFetch.chunkPlan(32.0, Instant.parse("2026-09-21T07:00:00Z"))
        var directionReads = 0
        val source = IwlsOnlineGateSource(folder.root, IwlsTransport { url ->
            val body = when {
                url.path.endsWith("/stations") -> stations
                url.path.endsWith("/metadata") -> """{"floodDirection":135,"ebbDirection":315}"""
                else -> {
                    val speed = url.query.startsWith("time-series-code=wcsp1&")
                    val code = if (speed) "wcsp1" else "wcdp1"
                    val chunk = plan.single { IwlsFetch.dataUrl(code, id, it).toString() == url.toString() }
                    if (start !in chunk.start..chunk.end) "[]" else {
                        val last = if (!speed && ++directionReads == 2) 2 else 1
                        (0..last).joinToString(",", "[", "]") {
                            """{"eventDate":"${start.plusSeconds(900L * it)}","value":1.0}"""
                        }
                    }
                }
            }
            IwlsResponse(200, body, null)
        })
        val result = source.fetch(gate, anchor, pendingEnd = end)
        assertEquals(2, directionReads)
        assertEquals(end, result.points.last().time)
        assertNull(result.matchedEnd)
    }
}
