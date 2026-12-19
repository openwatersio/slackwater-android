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
        assertEquals(listOf(TidePoint(start.plusSeconds(300), 1.5)), source.read(gauge, start, end)?.points)
        source.read(gauge, start, end)
        assertEquals(listOf("/api/v1/stations?code=07120"), requests.filter { "code=07120" in it })
        assertEquals(2, requests.count { it.startsWith("/api/v1/stations/abc123/data?time-series-code=wlo&") })
    }

    @Test fun chsRefreshesARetiredStationIdAndCachesItsReplacement() = runBlocking {
        val requests = mutableListOf<String>()
        var liveId = "old"
        val source = TideObservations { url ->
            requests += url.path
            when {
                url.path.endsWith("/stations") -> IwlsResponse(200, chsStation(liveId), null)
                url.path.endsWith("/$liveId/data") -> IwlsResponse(200, chsReading, null)
                else -> IwlsResponse(404, null, null)
            }
        }
        val gauge = ObservationGauge.Chs("07120")
        val expected = listOf(TidePoint(start.plusSeconds(300), 1.5))
        assertEquals(expected, source.read(gauge, start, end)?.points)
        liveId = "new"
        assertEquals(expected, source.read(gauge, start, end)?.points)
        assertEquals(expected, source.read(gauge, start, end)?.points)
        assertEquals(
            listOf("stations", "old/data", "old/data", "stations", "new/data", "new/data"),
            requests.map { it.removePrefix("/api/v1/").removePrefix("stations/") },
        )
    }

    @Test fun chsStopsAfterOneRefreshAndResolvesAgainOnTheNextPoll() = runBlocking {
        var lookups = 0
        val requestedIds = mutableListOf<String>()
        val source = TideObservations { url ->
            if (url.path.endsWith("/stations")) {
                IwlsResponse(200, chsStation("id${++lookups}"), null)
            } else {
                requestedIds += url.path.substringBeforeLast('/').substringAfterLast('/')
                if (lookups <= 2) IwlsResponse(404, null, null) else IwlsResponse(200, chsReading, null)
            }
        }
        val gauge = ObservationGauge.Chs("07120")
        assertNull(source.read(gauge, start, end))
        assertEquals(listOf("id1", "id2"), requestedIds)
        assertEquals(listOf(TidePoint(start.plusSeconds(300), 1.5)), source.read(gauge, start, end)?.points)
        assertEquals(listOf("id1", "id2", "id3"), requestedIds)
    }

    @Test fun chsKeepsTheCachedIdAfterADataErrorOtherThanNotFound() = runBlocking {
        var lookups = 0
        var dataRequests = 0
        val source = TideObservations { url ->
            if (url.path.endsWith("/stations")) {
                lookups++
                IwlsResponse(200, chsStation("abc123"), null)
            } else if (++dataRequests == 2) {
                IwlsResponse(403, null, null)
            } else {
                IwlsResponse(200, chsReading, null)
            }
        }
        val gauge = ObservationGauge.Chs("07120")
        val expected = listOf(TidePoint(start.plusSeconds(300), 1.5))
        assertEquals(expected, source.read(gauge, start, end)?.points)
        assertNull(source.read(gauge, start, end))
        assertEquals(expected, source.read(gauge, start, end)?.points)
        assertEquals(1, lookups)
        assertEquals(3, dataRequests)
    }

    @Test fun chsWithOnlyUncheckedReadingsLeavesTheTraceEmpty() = runBlocking {
        val source = TideObservations { url ->
            val body = if (url.path.endsWith("/stations")) chsStation("abc123") else chsReading.replace(
                "\"qcFlagCode\":\"1\"", "\"qcFlagCode\":\"2\"",
            )
            IwlsResponse(200, body, null)
        }
        assertNull(source.read(ObservationGauge.Chs("07120"), start, end))
    }

    @Test fun victoriaRejectsAmbiguousSeriesAndMismatchedFits() = runBlocking {
        // Victoria, IWLS /stations?code=07120 and /data?time-series-code=wlo, December 19, 2026 UTC.
        val id = "5cebf1df3d0f4a073c4bbd1e"
        val series = "5cebf1df3d0f4a073c4bbd19"
        val at = Instant.parse("2026-12-19T05:00:00Z")
        val fitted = ObservationGauge.Chs("07120", id)
        suspend fun read(gauge: ObservationGauge.Chs, ids: List<String>) = TideObservations { url ->
            val rows = ids.joinToString { """{"code":"wlo","id":"$it"}""" }
            IwlsResponse(200, if (url.path.endsWith("/stations"))
                """[{"code":"07120","id":"$id","operating":true,"timeSeries":[$rows]}]"""
            else """[{"eventDate":"$at","value":1.664,"timeSeriesId":"$series","qcFlagCode":"1","reviewed":false},
                {"eventDate":"$at","value":3.1,"timeSeriesId":"second","qcFlagCode":"1"}]""", null)
        }.read(gauge, at.minusSeconds(600), at)?.points
        val expected = listOf(TidePoint(at, 1.664))
        assertEquals(expected, read(fitted, listOf(series)))
        assertEquals(expected, read(ObservationGauge.Chs("07120"), listOf(series)))
        assertNull(read(fitted.copy(fittedStationId = "other"), listOf(series)))
        assertNull(read(fitted, listOf("other")))
        assertNull(read(fitted, listOf("")))
        assertNull(read(fitted, listOf(series, "second")))
        assertNull(read(ObservationGauge.Chs("07120"), listOf(series, "second")))
    }

    @Test fun lastAcceptedCorrectionAtOneInstantWins() = runBlocking {
        val corrected = chsReading.dropLast(1) + """,{"eventDate":"2026-12-06T16:05:00Z","value":1.8,"qcFlagCode":"1"}]"""
        val source = TideObservations { url ->
            IwlsResponse(200, if (url.path.endsWith("/stations")) chsStation("abc123") else corrected, null)
        }
        assertEquals(listOf(TidePoint(start.plusSeconds(300), 1.8)), source.read(ObservationGauge.Chs("07120"), start, end)?.points)
    }

    @Test fun httpFailuresDoNotWithdrawReadingsUnlessTheEndpointIsGone() = runBlocking {
        for (status in listOf(302, 403, 408, 429, 503)) {
            val client = TideObservations { IwlsResponse(status, null, null) }
            assertNull(client.fetch(stillwell, start, end))
        }
        for (body in listOf(null, "", "{}", """{"error":"unavailable"}""")) {
            val client = TideObservations { IwlsResponse(200, body, null) }
            assertNull(client.fetch(stillwell, start, end))
        }
        for (status in listOf(404, 410, 451)) {
            val client = TideObservations { IwlsResponse(status, null, null) }
            assertEquals(emptyList<TidePoint>(), client.fetch(ObservationGauge.Chs("07120"), start, end)?.points)
        }
        val timeout = TideObservations { IwlsResponse(408, null, null) }
        assertNull(timeout.fetch(ObservationGauge.Chs("07120", "victoria"), start, end))
        val gone = TideObservations { IwlsResponse(404, null, null) }
        assertEquals(emptyList<TidePoint>(), gone.fetch(stillwell, start, end)?.points)
    }

    @Test fun errorEnvelopeOnEitherChsRequestDoesNotWithdrawCachedMeasurements() = runBlocking {
        for (failLookup in listOf(true, false)) {
            val source = TideObservations { url ->
                val response = if (!failLookup && url.path.endsWith("/stations")) chsStation("victoria")
                    else """{"message":"temporarily unavailable"}"""
                IwlsResponse(200, response, null)
            }
            assertNull(source.fetch(ObservationGauge.Chs("07120"), start, end))
        }
    }

    private fun chsStation(id: String) =
        """[{"code":"07120","id":"$id","operating":true,"timeSeries":[{"code":"wlo"}]}]"""

    private val chsReading = """[{"eventDate":"2026-12-06T16:05:00Z","value":1.5,"qcFlagCode":"1"}]"""

    @Test fun unavailableMalformedAndEmptyResponsesLeaveThePredictionAlone() = runBlocking {
        for ((status, body) in listOf(503 to null, 200 to "{", 200 to response.replace("\"good\"", "\"suspect\"")
            .replace("\"preliminary\"", "\"suspect\""))) {
            assertNull(TideObservations { IwlsResponse(status, body, null) }.read(stillwell, start, end))
        }
    }
}
