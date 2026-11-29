package io.openwaters.slackwater.android

import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput

/**
 * Opens a station's page from the list through search, as a person would. [name] and [region] begin the card's
 * spoken description, so a station whose region merely mentions the name is never picked instead.
 */
fun ComposeTestRule.openStation(name: String, region: String) {
    waitUntil(30_000) { onAllNodesWithText("Search").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
    onNodeWithText("Search").performClick()
    onNode(hasSetTextAction()).performTextInput(name)
    val card = hasContentDescription("$name, $region", substring = true)
    // Search answers once the catalog has loaded, which a cold emulator can take most of a minute to do.
    waitUntil(60_000) { onAllNodes(card).fetchSemanticsNodes().isNotEmpty() }
    onAllNodes(card).onFirst().performClick()
}

/**
 * Taps the list footer's row tagged [rowTag] until a node matching [opened] appears, so only the screen it opens counts
 * as success. [opened] must not match anything on the list itself.
 */
fun ComposeTestRule.openFromFooter(rowTag: String, opened: SemanticsMatcher, timeoutMillis: Long = 60_000) {
    val list = onNode(hasScrollAction())
    var missed: Throwable? = null
    fun isOpen() = onAllNodes(opened).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    try {
        waitUntil("Footer row $rowTag opens its screen", timeoutMillis) {
            if (isOpen()) return@waitUntil true
            missed = try {
                list.performScrollToKey("footer")
                onNodeWithTag(rowTag).performClick()
                waitForIdle()
                null
            } catch (e: AssertionError) {
                // Cards resize while predictions load, which can drop the row from composition between the scroll and the tap.
                e
            } catch (e: IllegalArgumentException) {
                // The list adds its footer only once its state loads.
                e
            }
            isOpen()
        }
    } catch (e: ComposeTimeoutException) {
        missed?.let(e::addSuppressed)
        throw e
    }
}
