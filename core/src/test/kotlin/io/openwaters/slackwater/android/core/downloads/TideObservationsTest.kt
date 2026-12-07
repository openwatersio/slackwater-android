package io.openwaters.slackwater.android.core.downloads

import io.openwaters.slackwater.TidePoint
import io.openwaters.slackwater.iwls.IwlsResponse
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TideObservationsTest {
    private val start = Instant.parse("2026-12-06T16:00:00Z")
    private val end = start.plusSeconds(900)
    private val stillwell = ObservationGauge.Stillwell("coops/9447130", "noaa/9447130", "MLLW")
    private val response = """{
        "station":{"id":"coops/9447130","tide_station":"noaa/9447130"},
        "datum":"MLLW","frame":"gauge","status":"reporting","attribution":["NOAA CO-OPS"],
        "levels":[
            {"time":"2026-12-06T16:12:00Z","level":2.2,"flag":"good"},
            {"time":"2026-12-06T16:06:00Z","level":2.3,"flag":"preliminary"},
            {"time":"2026-12-06T16:09:00Z","level":99,"flag":"suspect"},
            {"time":"2026-12-06T16:10:00Z","level":"2.5","flag":"good"},
            {"time":"2026-12-06T16:11:00Z","level":1e100,"flag":"good"},
            {"time":"2026-12-06T16:16:00Z","level":99,"flag":"good"}
        ]
    }"""

    @Test fun stillwellReadsMetresInOrderAndIncludesCredit() = runBlocking {
        val source = TideObservations { url ->
            assertEquals("/water-levels/stations/coops/9447130/levels", url.path)
            assertEquals("start=${start}&end=${end}&units=meters&step=raw", url.query)
            IwlsResponse(200, response, null)
        }
        val got = source.read(stillwell, start, end)
        assertEquals(listOf(TidePoint(start.plusSeconds(360), 2.3), TidePoint(start.plusSeconds(720), 2.2)), got?.points)
        assertEquals(listOf("NOAA CO-OPS"), got?.attribution)
    }

    @Test fun stillwellRejectsAnUnverifiedDatumOrMissingCredit() = runBlocking {
        for ((from, to) in listOf("MLLW" to "MSL", "gauge\"" to "source\"", "noaa/9447130" to "noaa/9444900",
            "\"NOAA CO-OPS\"" to "", "\"reporting\"" to "\"offline\"")) {
            val source = TideObservations { IwlsResponse(200, response.replace(from, to), null) }
            assertNull(source.read(stillwell, start, end))
        }
    }

    @Test fun chsUsesThePublicCodeAndKeepsOnlyQualityControlledObservations() = runBlocking {
        val requests = mutableListOf<String>()
        val source = TideObservations { url ->
            requests += url.file
            val data = if (url.path.endsWith("/stations")) """[
                {"code":"07120","id":"abc123","operating":true,"timeSeries":[{"code":"wlo"}]}
            ]""" else """[
                {"eventDate":"2026-12-06T16:05:00Z","value":1.5,"qcFlagCode":"1"},
                {"eventDate":"2026-12-06T16:10:00Z","value":1.6,"qcFlagCode":"2"},
                {"eventDate":"2026-12-06T16:11:00Z","value":99,"qcFlagCode":"3"},
                {"eventDate":"2026-12-06T16:12:00Z","value":99},
                {"eventDate":"2026-12-06T16:16:00Z","value":99,"qcFlagCode":"1"}
            ]"""
            IwlsResponse(200, data, null)
        }
        val gauge = ObservationGauge.Chs("07120")
        assertEquals(listOf(TidePoint(start.plusSeconds(300), 1.5), TidePoint(start.plusSeconds(600), 1.6)),
            source.read(gauge, start, end)?.points)
        source.read(gauge, start, end)
        assertEquals(listOf("/api/v1/stations?code=07120"), requests.filter { "code=07120" in it })
        assertEquals(2, requests.count { it.startsWith("/api/v1/stations/abc123/data?time-series-code=wlo&") })
    }

    @Test fun unavailableMalformedAndEmptyResponsesLeaveThePredictionAlone() = runBlocking {
        for ((status, body) in listOf(503 to null, 200 to "{", 200 to response.replace("\"good\"", "\"suspect\"")
            .replace("\"preliminary\"", "\"suspect\""))) {
            assertNull(TideObservations { IwlsResponse(status, body, null) }.read(stillwell, start, end))
        }
    }
}
