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

    @Before fun disableAnimations() {
        previousScale = shell("settings get global animator_duration_scale").takeUnless { it.isEmpty() || it == "null" }
        shell("settings put global animator_duration_scale 0")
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

    private fun offset(): Float? = compose.onAllNodes(androidx.compose.ui.test.hasTestTag("detailTimeline"))
        .fetchSemanticsNodes().firstOrNull()?.config
        ?.getOrElseNullable(SemanticsProperties.HorizontalScrollAxisRange) { null }?.value?.invoke()

    /**
     * The pills return 450 ms after rest on the controller's own clock, which is real time, so step paused frames
     * with real time between them until the pill tagged [tag] appears.
     */
    private fun awaitPill(tag: String) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (compose.onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().isEmpty() &&
            SystemClock.uptimeMillis() < deadline) {
            compose.mainClock.advanceTimeByFrame()
            SystemClock.sleep(16)
        }
    }

    /** Steps [frames] paused frames and returns the strip's offset after each one. */
    private fun frames(frames: Int) = (1..frames).map { compose.mainClock.advanceTimeByFrame(); offset() }

    @Test fun detailOpensOnNowAndCommentaryAndNowLandWithoutTravel() {
        compose.mainClock.autoAdvance = false
        val link = Intent(Intent.ACTION_VIEW, internalStationLink(StationId("noaa/9449880"))).setPackage(context.packageName)
        ActivityScenario.launch<MainActivity>(link).use {
            // A process reads the animator scale when it opens its first window, and hears of later changes from
            // the window manager, so only check once the activity has one.
            val heard = SystemClock.uptimeMillis() + 10_000
            while (ValueAnimator.areAnimatorsEnabled() && SystemClock.uptimeMillis() < heard) SystemClock.sleep(50)
            assertTrue("The app never saw animations turned off", !ValueAnimator.areAnimatorsEnabled())
            // Predictions load off the frame clock, so give them real time between paused frames.
            val deadline = SystemClock.uptimeMillis() + 60_000
            while ((offset() ?: 0f) == 0f && SystemClock.uptimeMillis() < deadline) {
                compose.mainClock.advanceTimeByFrame()
                SystemClock.sleep(16)
            }
            val opened = offset()
            assertTrue("The strip never laid out", opened != null && opened > 0f)
            // An ordinary opening rides two hours, 36 units, over 650 ms.
            assertEquals("The opening travelled", listOf(opened), frames(60).distinct())
            awaitPill("detailCommentary")
            assertEquals("Waiting for the pills moved the strip", opened, offset())
            compose.onNodeWithTag("detailCommentary").performClick()
            val after = frames(30)
            assertNotEquals("Commentary did not move the strip", opened, after.first())
            assertEquals("Commentary travelled instead of landing", listOf(after.first()), after.distinct())
            awaitPill("detailNow")
            compose.onNodeWithTag("detailNow").performClick()
            val home = frames(30)
            // Now refreshes the session's now, a few seconds and a fraction of a unit past the opening.
            assertEquals("Now travelled instead of landing", listOf(home.first()), home.distinct())
            assertEquals("Now did not return home", opened!!, home.first()!!, 1f)
        }
    }
}
