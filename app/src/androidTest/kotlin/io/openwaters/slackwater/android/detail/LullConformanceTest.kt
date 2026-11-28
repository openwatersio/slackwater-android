package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.CurrentEvent
import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.core.planning.*
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.core.timeline.*
import io.openwaters.slackwater.android.data.ReadingPreferences
import io.openwaters.slackwater.android.sharing.PrintTableFormat
import java.time.*
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Scrubber §9.2 and §10, current charts §5, detail §8.6: a same-direction lull is named as a minimum. */
class LullConformanceTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val zone = ZoneId.of("America/Vancouver")
    private val start = Instant.parse("2026-11-06T16:00:00Z")
    private fun at(hours: Double) = start.plusSeconds((hours * 3600).toLong())
    private val station = StationIdentity(StationId("fixture/lull"), "Lull Pass", "", 49.1, -123.2, StationKind.Current, timezone = zone.id)

    // A flood that eases from 2.3 kn to 0.7 kn at hour 6 and builds again, without reversing.
    private val series = PredictionSeries.Current(
        (0..72).map { CurrentPoint(at(it / 6.0), 1.5 + 0.8 * cos(PI * it / 36.0)) },
        listOf(CurrentEvent(at(0.0), 2.3, CurrentEventKind.MAX_FLOOD), CurrentEvent(at(6.0), 0.7, CurrentEventKind.MIN_FLOOD),
            CurrentEvent(at(12.0), 2.3, CurrentEventKind.MAX_FLOOD)),
        60.0, 240.0)

    private fun strip(selected: Instant) = compose.setContent {
        Column(Modifier.width(360.dp)) {
            TimelineCanvas(station, series, emptyList(), selected, selected, Modifier.testTag("plot"), showSky = false)
        }
    }

    @Test fun theLeadNamesTheLullAtItsMoment() {
        strip(at(6.0))
        // The lead header speaks the whole reading, state first.
        val lead = hasContentDescription("Minimum flood, ", substring = true)
        compose.waitUntil(10_000) { compose.onAllNodes(lead).fetchSemanticsNodes().isNotEmpty() }
        val spoken = compose.onNode(lead).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        assertTrue(spoken, spoken.startsWith("Minimum flood, "))
    }

    @Test fun theCommentaryStopsAtTheLullBeforeTheNextMaximum() {
        strip(at(5.0))
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("detailCommentary", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasAnyAncestor(hasTestTag("detailCommentary")) and hasText("Minimum flood", substring = true), useUnmergedTree = true)
            .assertExists()
    }

    @Test fun theScheduleNamesTheLullWithItsSpeed() {
        val repository = object : PredictionRepository {
            override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose) =
                PredictionResult.Ready(id, span, "fixture", StationCapabilities.HARMONIC_CURRENT, series)
        }
        val day = start.atZone(zone).toLocalDate()
        val controller = TimelineController(start, zone, TimelineWindow.fixed(day, zone), 40.0, TimelineMode.CONTINUOUS,
            initialSelection = start, reduceMotion = true)
        val timeline = DetailTimeline(controller, null, repository, station, zone, series, emptyList())
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) { DetailSchedule(station, timeline, ReadingPreferences(), repository, 0) { } }
        }
        val row = hasTestTag("schedule-event-${at(6.0)}")
        compose.waitUntil(30_000) { compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasAnyAncestor(row) and hasText("MINIMUM FLOOD", substring = true), useUnmergedTree = true).assertExists()
        compose.onNode(hasAnyAncestor(row) and hasText("0.7 kn"), useUnmergedTree = true).assertExists()
    }

    @Test fun thePrintedTableKeepsTheLullOutOfTheMaximumColumns() {
        val range = printRange(PrintSpan.MONTH, start, zone)
        val lull = PrintEntry(at(6.0), PrintEventKind.MIN_FLOOD, speedKnots = 0.7, setDegrees = 60.0)
        val table = PrintableTable(station, PrintSpan.MONTH, range, zone, listOf(range),
            listOf(PrintDay(start.atZone(zone).toLocalDate(), null, null, listOf(lull))), 60.0, 240.0, "fixture", null, null, start)
        val fmt = PrintTableFormat(context, table, ReadingPreferences(), Locale.US)
        assertEquals("Minimum flood", fmt.name(PrintEventKind.MIN_FLOOD))
        assertFalse(PrintEventKind.MIN_FLOOD in fmt.groups)
        assertEquals("${fmt.time(lull.time)} 0.7 kn", fmt.monthNote(lull))
        val week = fmt.weekCells(lull)
        assertEquals(listOf("Minimum flood", "0.7"), week.subList(1, 3))
        assertNotEquals("—", week[3])
        // An eclipse note keeps only its time.
        val eclipse = PrintEntry(at(6.0), PrintEventKind.LUNAR_ECLIPSE, peak = at(7.0))
        assertEquals(fmt.time(eclipse.time), fmt.monthNote(eclipse))
        // An eclipse note comes first even when the minimum is earlier in the day.
        val early = lull.copy(time = at(1.0))
        assertEquals(listOf(PrintEventKind.LUNAR_ECLIPSE, PrintEventKind.MIN_FLOOD),
            fmt.monthNotes(PrintDay(start.atZone(zone).toLocalDate(), null, null, listOf(early, eclipse))).map { it.kind })
    }
}
