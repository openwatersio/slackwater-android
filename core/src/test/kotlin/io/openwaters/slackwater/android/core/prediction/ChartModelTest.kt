package io.openwaters.slackwater.android.core.prediction

import io.openwaters.slackwater.HarmonicConstituent
import io.openwaters.slackwater.Station
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChartModelTest {
    private val second = Instant.parse("2026-11-06T03:00:00Z")

    /**
     * A drag can stop between two seconds; the lead reads the engine at the second it is in, over the one-second window
     * iOS's lead asks for (`TideDetailView.exactHeight`), which sets the nodal corrections (scrubber §9.1).
     */
    @Test fun aMomentBetweenSecondsReadsTheEngineAtItsWholeSecondAsIosAsks() {
        val station = Station(listOf(HarmonicConstituent("M2", 1.0, 0.0)), 2.474907875531561)
        val model = ChartModel.Tide(subordinate = false, heights = station::heights)
        val whole = station.heights(second, second.plusSeconds(1), 1.0).first().heightMetres
        val next = station.heights(second.plusSeconds(1), second.plusSeconds(2), 1.0).first().heightMetres
        // The two seconds differ, so a reading between them would land between them too.
        assertNotEquals(whole, next, 1e-9)
        assertEquals(whole, model.height(second.plusMillis(500))!!, 0.0)
        assertEquals(whole, model.height(second.plusNanos(999_999_999))!!, 0.0)
        assertEquals(whole, model.height(second)!!, 0.0)
    }

    /** An engine that can't give a height there leaves the lead on the loaded samples rather than failing the frame. */
    @Test fun anEngineThatRejectsTheMomentGivesNoHeight() {
        val model = ChartModel.Tide(subordinate = true) { _, _, _ ->
            throw IllegalArgumentException("Cannot bracket subordinate curve")
        }
        assertNull(model.height(second))
    }
}
