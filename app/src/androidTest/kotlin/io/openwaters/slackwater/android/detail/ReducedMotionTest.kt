package io.openwaters.slackwater.android.detail

import android.animation.ValueAnimator
import android.content.Intent
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.MainActivity
import io.openwaters.slackwater.android.core.station.StationId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Turns off system animations, Android's Reduce Motion, and checks that the detail page opens on now and that a
 * commentary or Now tap lands on its target in one frame. The frame clock is paused, so any travel shows as intermediate
 * offsets between frames.
 */
class ReducedMotionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var previousScale: String? = null

    private fun shell(command: String): String =
        instrumentation.uiAutomation.executeShellCommand(command).use { pipe ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pipe).bufferedReader().readText().trim()
        }

    /**
     * A process reads the animator scale from the window manager as it opens its window session, and hears of later
     * changes only once a window is added. A window opened just after the setting is written can read the old scale
     * and then miss the change, so the setting is written while the station list's window is up, and the detail page
     * opens only once the app has heard it.
     */
    @Before fun disableAnimations() {
        previousScale = shell("settings get global animator_duration_scale").takeUnless { it.isEmpty() || it == "null" }
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use {
            shell("settings put global animator_duration_scale 0")
            val heard = SystemClock.uptimeMillis() + 10_000
            while (ValueAnimator.areAnimatorsEnabled() && SystemClock.uptimeMillis() < heard) SystemClock.sleep(50)
            assertTrue("The app never saw animations turned off", !ValueAnimator.areAnimatorsEnabled())
        }
    }

    @After fun restoreAnimations() {
        // Android 8 keeps its current scale when the row is deleted, so write the default back instead.
        shell("settings put global animator_duration_scale ${previousScale ?: "1"}")
        if ((previousScale?.toFloatOrNull() ?: 1f) == 0f) return
        // Later tests in this process must not inherit the reduced setting.
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (!ValueAnimator.areAnimatorsEnabled() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
        assertTrue("The app never saw animations restored", ValueAnimator.areAnimatorsEnabled())
    }

    private fun strip() = compose.onAllNodes(androidx.compose.ui.test.hasTestTag("detailTimeline"))
        .fetchSemanticsNodes().firstOrNull()?.config

    /** The strip's laid-out offset, which is relative to the loaded coverage and moves when a week loads. */
    private fun offset(): Float? =
        strip()?.getOrElseNullable(SemanticsProperties.HorizontalScrollAxisRange) { null }?.value?.invoke()

    /**
     * The selected moment as the strip speaks it, to the minute, whatever coverage is loaded: the date, clock and zone
     * that end its state description. The reading ahead of them is left out: this checks travel, and
     * LeadReadingReplacementTest checks the reading. On a subordinate tide or a current, an exact reading that lands a
     * frame after the interpolated one can round to a different last digit at the same moment.
     */
    private fun selected(): String? = strip()?.getOrElseNullable(SemanticsProperties.StateDescription) { null }
        ?.split(", ")?.takeLast(2)?.joinToString(", ")

    /**
     * The pills return 450 ms after rest on the controller's own clock, which is real time, so step paused frames
     * with real time between them until the pill tagged [tag] appears.
     */
    private fun awaitPill(tag: String, within: Long = 10_000): Boolean {
        val deadline = SystemClock.uptimeMillis() + within
        while (!shown(tag) && SystemClock.uptimeMillis() < deadline) {
            compose.mainClock.advanceTimeByFrame()
            SystemClock.sleep(16)
        }
        return shown(tag)
    }

    private fun shown(tag: String) =
        compose.onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    /** Steps [frames] paused frames and returns the selected moment after each one. */
    private fun frames(frames: Int) = (1..frames).map { compose.mainClock.advanceTimeByFrame(); selected() }

    @Test fun detailOpensOnNowAndCommentaryAndNowLandWithoutTravel() {
        compose.mainClock.autoAdvance = false
        val link = Intent(Intent.ACTION_VIEW, internalStationLink(StationId("noaa/9449880"))).setPackage(context.packageName)
        ActivityScenario.launch<MainActivity>(link).use {
            assertTrue("The detail page opened with animations on", !ValueAnimator.areAnimatorsEnabled())
            // Predictions load off the frame clock, so give them real time between paused frames.
            val deadline = SystemClock.uptimeMillis() + 60_000
            while ((offset() ?: 0f) == 0f && SystemClock.uptimeMillis() < deadline) {
                compose.mainClock.advanceTimeByFrame()
                SystemClock.sleep(16)
            }
            assertTrue("The strip never laid out", (offset() ?: 0f) > 0f)
            val opened = selected()
            // An ordinary opening rides two hours over 650 ms, through every minute between.
            assertEquals("The opening travelled", listOf(opened), frames(60).distinct())
            assertTrue("The commentary pill never appeared", awaitPill("detailCommentary"))
            assertEquals("Waiting for the pills moved the strip", opened, selected())
            // Home hides the Now pill, so the page opened within 200 seconds of now.
            assertTrue("The page did not open on now", !shown("detailNow"))
            // A stop within 200 seconds of now still counts as home and shows no Now pill, so step on to the next.
            var after = listOf(opened)
            for (tap in 1..3) {
                compose.onNodeWithTag("detailCommentary").performClick()
                after = frames(30)
                assertEquals("Commentary travelled instead of landing", listOf(after.first()), after.distinct())
                if (awaitPill("detailNow", 2_000)) break
                assertTrue("The commentary pill never returned", awaitPill("detailCommentary"))
            }
            assertNotEquals("Commentary did not move the strip", opened, after.first())
            assertTrue("The Now pill never appeared away from now", shown("detailNow"))
            compose.onNodeWithTag("detailNow").performClick()
            val home = frames(30)
            assertNotEquals("Now did not move the strip", after.first(), home.first())
            assertEquals("Now travelled instead of landing", listOf(home.first()), home.distinct())
            assertTrue("Now did not return home", !shown("detailNow"))
        }
    }
}
