package io.openwaters.slackwater.android.stations

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The Near Me and search filter draws Material's small 32 dp chips, each still a 48 dp touch target (#311). */
class SeriesChipsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun chipsAreSmallButKeepTheirTouchTarget() {
        lateinit var density: Density
        compose.setContent {
            density = LocalDensity.current
            SeriesChips(null) {}
        }
        for (label in listOf("Show all", "Show tides", "Show currents")) {
            val node = compose.onNodeWithContentDescription(label).fetchSemanticsNode()
            with(density) {
                val touch = node.touchBoundsInRoot
                assertTrue("$label touch target ${touch.size}", touch.height >= 48.dp.toPx() - 1 && touch.width >= 48.dp.toPx() - 1)
                assertTrue("$label chip is ${node.size.height.toDp()} tall", node.size.height <= 32.dp.roundToPx())
            }
        }
    }
}
