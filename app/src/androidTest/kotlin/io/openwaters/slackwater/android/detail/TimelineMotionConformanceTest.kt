package io.openwaters.slackwater.android.detail

import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import io.openwaters.slackwater.CurrentEvent
import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.core.prediction.PredictionPurpose
import io.openwaters.slackwater.android.core.prediction.PredictionRepository
import io.openwaters.slackwater.android.core.prediction.PredictionResult
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.prediction.TimeSpan
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.timeline.MagneticTargets
import io.openwaters.slackwater.android.core.timeline.TimelineAction
import io.openwaters.slackwater.android.core.timeline.TimelineController
import io.openwaters.slackwater.android.core.timeline.TimelineMotion
import io.openwaters.slackwater.android.core.timeline.TimelineWindow
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class TimelineMotionConformanceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun nowInterruptsAnInFlightRide() = returnsHomeDuring(TimelineMotion.RIDE)

    @Test fun nowInterruptsAnInFlightMagneticSettle() = returnsHomeDuring(TimelineMotion.MAGNETIC_SETTLE)

    @Test fun foregroundRefreshInterruptsANearHomeMagneticSettle() =
        returnsHomeDuring(TimelineMotion.MAGNETIC_SETTLE, foreground = true)

    private fun returnsHomeDuring(motion: TimelineMotion, foreground: Boolean = false) {
        val now = Instant.parse("2026-11-06T12:00:00Z")
        val refreshed = now.plusSeconds(86_400)
        val zone = ZoneOffset.UTC
        val from = if (foreground) now.minusSeconds(60) else now.plusSeconds(10_800)
        val target = when {
            foreground -> now.plusSeconds(120)
            motion == TimelineMotion.RIDE -> from.plusSeconds(14_400)
            else -> from.plusSeconds(720)
        }
        val station = StationIdentity(StationId("fixture"), "Fixture Pass", "", 49.0, -123.0, StationKind.Current)
        val commentary = CurrentEvent(refreshed.plusSeconds(3600), 1.0, CurrentEventKind.MAX_FLOOD)
        val samples = listOf(CurrentPoint(now.minusSeconds(3600), 1.0), CurrentPoint(commentary.time.plusSeconds(3600), 1.0))
        val series = PredictionSeries.Current(samples, listOf(commentary), null, null)
        val controller = TimelineController(now, zone, TimelineWindow.fixed(now.atZone(zone).toLocalDate(), zone),
            360.0, initialSelection = from, clockMillis = { compose.mainClock.currentTime })
        val repository = object : PredictionRepository {
            override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose): PredictionResult =
                error("The fixture already covers both requests")
        }
        val timeline = DetailTimeline(controller, null, repository, station, zone, series, emptyList())
        compose.mainClock.autoAdvance = false
        compose.setContent {
            DetailTimelineEffects(timeline, station, thresholdKnots = 0.5, showSky = false)
            TimelineCanvas(station, series, emptyList(), timeline.state.selected, timeline.state.now,
                showSky = false, controlsVisible = timeline.state.pillsVisible,
                inputModifier = { spoken -> Modifier.detailTimelineInput(timeline, spoken) })
        }

        compose.mainClock.advanceTimeBy(550)
        compose.runOnIdle { timeline.dispatch(TimelineAction.Tick) }
        compose.mainClock.advanceTimeByFrame()
        val nowPill = compose.onNodeWithTag("detailNow")
        if (foreground) nowPill.assertDoesNotExist() else nowPill.assertExists()

        compose.runOnIdle {
            if (motion == TimelineMotion.RIDE) timeline.jump(target)
            else {
                timeline.dispatch(TimelineAction.Targets(MagneticTargets(listOf(target))))
                timeline.dispatch(TimelineAction.BeginDrag)
                timeline.dispatch(TimelineAction.EndDrag(momentum = false))
            }
            assertEquals(motion, timeline.state.motion)
        }
        compose.mainClock.advanceTimeBy(96)
        val interrupted = compose.runOnIdle { timeline.state }
        assertEquals(motion, interrupted.motion)
        assertTrue("The mounted strip had not started moving", interrupted.selected > from && interrupted.selected < target)

        assertEquals(foreground, interrupted.home)
        val request = if (foreground) TimelineAction.Foreground(refreshed) else TimelineAction.Now(refreshed)
        compose.runOnIdle {
            timeline.dispatch(request)
            val homeRequest = timeline.state
            assertNotEquals(interrupted.generation, homeRequest.generation)
            timeline.dispatch(TimelineAction.AnimationFrame(interrupted.generation, 1.0))
            assertEquals(homeRequest, timeline.state)
        }
        compose.mainClock.advanceTimeBy(96)
        nowPill.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(804)
        compose.runOnIdle {
            assertEquals(refreshed, timeline.state.now)
            assertEquals(refreshed, timeline.state.selected)
            assertEquals(refreshed.atZone(zone).toLocalDate(), timeline.state.anchor)
            assertEquals(TimelineMotion.RESTING, timeline.state.motion)
            assertTrue(timeline.state.pillsVisible)
        }
        compose.onNodeWithTag("detailCommentary").assertExists()
        nowPill.assertDoesNotExist()
    }
}
