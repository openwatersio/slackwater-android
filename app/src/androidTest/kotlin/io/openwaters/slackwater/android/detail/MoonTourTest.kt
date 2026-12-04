package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.onNodeWithText
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.core.prediction.PredictionPurpose
import io.openwaters.slackwater.android.core.prediction.PredictionRepository
import io.openwaters.slackwater.android.core.prediction.PredictionResult
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.prediction.TimeSpan
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.timeline.TimelineController
import io.openwaters.slackwater.android.core.timeline.TimelineDay
import io.openwaters.slackwater.android.core.timeline.TimelineMotion
import io.openwaters.slackwater.android.core.timeline.TimelineWindow
import io.openwaters.slackwater.android.core.tour.TourCoach
import io.openwaters.slackwater.android.core.tour.TourStep
import io.openwaters.slackwater.android.data.ReadingPreferencesStore
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MoonTourTest {
    @get:Rule val compose = createComposeRule()

    @Test fun theSkyTourJumpsDirectlyWithReduceMotion() = checkSkyTour(reduceMotion = true)

    @Test fun theSkyTourRidesWithOrdinaryMotion() = checkSkyTour(reduceMotion = false)

    private fun checkSkyTour(reduceMotion: Boolean) {
        val now = Instant.parse("2026-11-06T12:00:00Z")
        val zone = ZoneOffset.UTC
        val day = now.atZone(zone).toLocalDate()
        val sunset = now.plusSeconds(6 * 3600)
        val stars = sunset.plusSeconds(3600)
        val moon = sunset.plusSeconds(5 * 3600)
        val days = listOf(
            TimelineDay(day, sunset = sunset, moonrise = sunset.plusSeconds(2 * 3600)),
            TimelineDay(day.plusDays(1), sunrise = sunset.plusSeconds(12 * 3600), moonset = sunset.plusSeconds(8 * 3600)),
        )
        val station = StationIdentity(StationId("fixture"), "Fixture Pass", "", 49.0, -123.0, StationKind.Tide)
        val repository = object : PredictionRepository {
            override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose): PredictionResult =
                error("The fixture already covers the tour targets")
        }
        val controller = TimelineController(now, zone, TimelineWindow.fixed(day, zone), 360.0,
            initialSelection = now, reduceMotion = reduceMotion)
        val timeline = DetailTimeline(controller, null, repository, station, zone,
            PredictionSeries.Tide(emptyList(), emptyList(), emptyList()), days)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "tour-sky-${UUID.randomUUID()}.preferences_pb")
        val preferencesJob = SupervisorJob()
        val preferences = ReadingPreferencesStore.open(file, CoroutineScope(preferencesJob + Dispatchers.IO))
        try {
            val coach = TourCoach {}
            coach.arm(seen = false)
            compose.mainClock.autoAdvance = false
            compose.setContent {
                DetailTimelineEffects(timeline, station, thresholdKnots = 0.5, showSky = true)
                DetailTour(coach, coach.state.collectAsState().value, station.id, station.name, timeline,
                    remember { TourAnchors() }, rememberScrollState(), showSky = true,
                    moonCardAvailable = true, preferences = preferences, beforeScroll = {})
            }
            compose.waitUntil(10_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodesWithTag("tour-next").fetchSemanticsNodes().size == 1
            }
            assertEquals(TourStep.READ, coach.state.value.step)
            val next = compose.onNodeWithTag("tour-next")
            fun reach(step: TourStep, from: Instant, to: Instant) {
                next.performSemanticsAction(SemanticsActions.OnClick)
                compose.runOnIdle {
                    assertEquals(step, coach.state.value.step)
                    assertEquals(if (reduceMotion) to else from, timeline.state.selected)
                    assertEquals(if (reduceMotion) TimelineMotion.RESTING else TimelineMotion.RIDE, timeline.state.motion)
                }
                compose.mainClock.advanceTimeBy(96)
                compose.runOnIdle {
                    if (reduceMotion) assertEquals(to, timeline.state.selected)
                    else assertTrue(timeline.state.selected > from && timeline.state.selected < to)
                }
                compose.mainClock.advanceTimeBy(400)
                compose.runOnIdle { assertEquals(to, timeline.state.selected) }
            }
            reach(TourStep.STARS, now, stars)
            reach(TourStep.MOON, stars, moon)
        } finally {
            runBlocking { preferencesJob.cancelAndJoin() }
            file.delete()
        }
    }

    @Test fun restoredMoonMarkWaitsForThePageAndSkipsWhenCoverageIsLost() {
        val coach = TourCoach {}
        val station = StationId("noaa/9449880")
        coach.arm(seen = false)
        coach.begin(station, starsAvailable = false, moonAvailable = false)
        coach.advance(moonCardAvailable = true)

        val selected = mutableStateOf<Instant?>(null)
        compose.setContent {
            val available = selected.value?.let { rememberDetailMoon(it) != null }
            DetailTour(coach, coach.state.collectAsState().value, station, "Friday Harbor", null,
                remember { TourAnchors() }, rememberScrollState(), showSky = false,
                moonCardAvailable = available, beforeScroll = {})
        }
        compose.onNodeWithText("Moon details").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(TourStep.MOON_CARD, coach.state.value.step)
            selected.value = Instant.parse("2026-11-06T08:00:00Z")
        }
        compose.onNodeWithText("Moon details").assertExists()
        compose.runOnIdle { selected.value = Instant.parse("1900-11-06T08:00:00Z") }
        compose.waitUntil { coach.state.value.step == TourStep.STAR }
        compose.onNodeWithText("Moon details").assertDoesNotExist()
        compose.onNodeWithText("Favorites").assertExists()
    }
}
