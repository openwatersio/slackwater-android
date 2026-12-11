package io.openwaters.slackwater.android.detail

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.TidePoint
import io.openwaters.slackwater.android.core.downloads.ObservationGauge
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.timeline.ChartScene
import io.openwaters.slackwater.android.core.station.SpeedUnitKind
import io.openwaters.slackwater.android.data.BundledStationCatalog
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TideObservationChartTest {
    @Test fun usesThePackagedGaugeAndAvailability() = runBlocking {
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        val stations = BundledStationCatalog(assets).identities().associateBy { it.id }
        val records = DetailRecords(assets)
        assertEquals(
            ObservationGauge.Stillwell("coops/9447130", "noaa/9447130", "MLLW"),
            records.metadata(stations.getValue(StationId("noaa/9447130"))).observationGauge,
        )
        assertTrue(stations.getValue(StationId("chs/07120")).chsObservationsAvailable)
        assertFalse(stations.getValue(StationId("chs/07774")).chsObservationsAvailable)
        assertNull(records.metadata(stations.getValue(StationId("slackwater/1-malibu"))).observationGauge)
    }

    @Test fun measuredTraceLeavesGapsAndCanAdvancePastSessionNow() {
        val now = Instant.parse("2026-12-06T16:00:00Z")
        val series = PredictionSeries.Tide((-15..15).map { TidePoint(now.plusSeconds(it * 3600L), 1.0) },
            emptyList(), emptyList())
        val scene = ChartScene(series, emptyList(), 0.5, false)
        val observations = listOf(-9000L, -7800L, -3600L, -2400L, 1200L).map { TidePoint(now.plusSeconds(it), 3.0) }
        val scale = ChartScale(2f, 2f)
        val bitmap = Bitmap.createBitmap(400, 413, Bitmap.Config.ARGB_8888)
        ChartDrawing(Canvas(bitmap), 400f, now, now.minusSeconds(3600)).plot(
            scene, scale, emptyList(), ZoneOffset.UTC, Locale.US, DateTimeFormatter.ISO_LOCAL_TIME,
            false, SpeedUnitKind.KNOTS, false, emptyList(), emptyList(), false, false, false, emptyList(),
            offscreen = true, observations = observations,
        )
        fun observedAt(x: Int): Boolean {
            val pixel = bitmap.getPixel(x, 209)
            return Color.alpha(pixel) >= 240 && (pixel or Color.BLACK) == Color.WHITE
        }
        assertTrue(observedAt(158))
        assertFalse(observedAt(172))
        assertTrue(observedAt(185))
        assertTrue(observedAt(206))
        val predictedY = scale.y(1.0).toInt() + 2
        assertEquals(0xff38bdf8.toInt(), bitmap.getPixel(182, predictedY))
        assertEquals(0xff38bdf8.toInt(), bitmap.getPixel(200, predictedY))
    }
}
