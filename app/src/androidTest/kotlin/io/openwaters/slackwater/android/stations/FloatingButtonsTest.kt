package io.openwaters.slackwater.android.stations

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.R
import java.time.Instant
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** List §10: Search and Map are 56-unit round icon buttons floating over the cards (#310). */
class FloatingButtonsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun searchAndMapAreRoundIconButtonsOverTheList() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = StationListModel.get(context)
        compose.setContent { StationListScreen(model, {}, {}, {}, Instant.now(), onMap = {}) }
        compose.waitUntil(60_000) { model.state.value != null }
        val list = compose.onNode(hasScrollAction())
        val listBounds = list.fetchSemanticsNode().boundsInRoot
        val size = with(compose.density) { 56.dp.toPx() }
        val buttons = listOf(R.string.list_search, R.string.map_open).map { label ->
            val description = context.getString(label)
            val node = compose.onNodeWithContentDescription(description).fetchSemanticsNode()
            assertTrue("$description shows text", node.config.getOrNull(SemanticsProperties.Text).isNullOrEmpty())
            val bounds = node.boundsInRoot
            assertTrue("$description is ${bounds.size}, not 56 dp", abs(bounds.width - size) <= 1f && abs(bounds.height - size) <= 1f)
            // The whole touch target is the button itself, so a tap near its edge never reaches a card beneath.
            assertEquals("$description's touch target", bounds, node.touchBoundsInRoot)
            // Cards scroll under the button rather than stopping above it.
            assertTrue("The list ends at ${listBounds.bottom}, above $description at ${bounds.bottom}", listBounds.bottom > bounds.bottom)
            bounds
        }
        // At the end of the list, the last row sits clear of both buttons.
        repeat(30) { list.performTouchInput { swipeUp() } }
        compose.waitForIdle()
        val last = list.fetchSemanticsNode().children.maxBy { it.boundsInRoot.bottom }.boundsInRoot
        assertTrue("The last row ends at ${last.bottom}, under the buttons at ${buttons.minOf { it.top }}",
            last.bottom <= buttons.minOf { it.top })
    }
}
