package io.openwaters.slackwater.android

import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.printToString

/**
 * Opens a station's page from the list through search, as a person would. [name] and [region] begin the card's
 * spoken description, so a station whose region merely mentions the name is never picked instead.
 */
fun ComposeTestRule.openStation(name: String, region: String) {
    waitUntil(30_000) { onAllNodesWithContentDescription("Search").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
    onNodeWithContentDescription("Search").performClick()
    onNode(hasSetTextAction()).performTextInput(name)
    val card = hasContentDescription("$name, $region", substring = true)
    // Search answers once the catalog has loaded, which a cold emulator can take most of a minute to do.
    waitForStationSearchResult(name, card, 60_000)
    onAllNodes(card).onFirst().performClick()
}

/** Captures the query, filter and visible results when a station lookup times out. */
fun ComposeTestRule.waitForStationSearchResult(query: String, card: SemanticsMatcher, timeoutMillis: Long) {
    try {
        waitUntil("Search shows $query", timeoutMillis) { onAllNodes(card).fetchSemanticsNodes().isNotEmpty() }
    } catch (error: ComposeTimeoutException) {
        val snapshot = runCatching {
            val editor = onAllNodes(hasSetTextAction()).printToString(maxDepth = 0)
            val screen = onRoot().printToString(maxDepth = 8).takeLast(8_000)
            "$editor\n$screen"
        }
        error.addSuppressed(snapshot.fold({ AssertionError(it) }, { it }))
        throw error
    }
}

/**
 * Taps the list footer's row tagged [rowTag] until a node matching [opened] appears, so only the screen it opens counts
 * as success. [opened] must not match anything on the list itself.
 */
fun ComposeTestRule.openFromFooter(rowTag: String, opened: SemanticsMatcher, timeoutMillis: Long = 60_000) {
    val list = onNode(hasScrollAction())
    // Cards resize while predictions load, which can drop the row from composition between the scroll and the tap, and
    // the list adds its footer only once its state loads.
    tapUntilOpen("Footer row $rowTag opens its screen", opened, timeoutMillis) {
        list.performScrollToKey("footer")
        onNodeWithTag(rowTag).performClick()
    }
}

/**
 * Taps the button matching [button] until its menu shows a node matching [item], and returns that menu item. Only an
 * item inside a popup counts, so a matching label on the page never passes for the open menu. A page that is still
 * filling in can move the button between the scroll and the tap, and the tap then lands beside it. [button] must sit
 * in a scrolling container, since each attempt scrolls it into view first.
 */
fun ComposeTestRule.openMenu(button: SemanticsMatcher, item: SemanticsMatcher, timeoutMillis: Long = 60_000): SemanticsNodeInteraction {
    val inMenu = item and hasAnyAncestor(isPopup())
    tapUntilOpen("Menu opens with its item", inMenu, timeoutMillis) { onNode(button).performScrollTo().performClick() }
    return onNode(inMenu)
}

/**
 * Runs [tap] until a dialog window shows a node matching [inDialog], so a matching label on the page beneath never passes
 * for the open dialog. On Android 8 a tap can open a dialog whose window attaches a moment after the tap settles, and a
 * page still filling in can move the tapped control so the tap lands beside it; one-shot asserts after the tap failed
 * both ways ([#330](https://github.com/openwatersio/slackwater-android/issues/330)). [tap] runs again only while the
 * dialog is absent, so it must be safe to repeat: open a dialog, never toggle one.
 */
fun ComposeTestRule.openDialog(inDialog: SemanticsMatcher, timeoutMillis: Long = 30_000, tap: () -> Unit) {
    tapUntilOpen("Dialog opens with ${inDialog.description}", inDialog and hasAnyAncestor(isDialog()), timeoutMillis, tap)
}

/** Runs [tap] until a node matching [opened] appears, keeping the last missed tap's error for the timeout's report. */
private fun ComposeTestRule.tapUntilOpen(description: String, opened: SemanticsMatcher, timeoutMillis: Long, tap: () -> Unit) {
    var missed: Throwable? = null
    fun isOpen() = onAllNodes(opened).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    try {
        waitUntil(description, timeoutMillis) {
            if (isOpen()) return@waitUntil true
            missed = try {
                tap()
                waitForIdle()
                null
            } catch (e: AssertionError) {
                e
            } catch (e: IllegalArgumentException) {
                e
            }
            isOpen()
        }
    } catch (e: ComposeTimeoutException) {
        missed?.let(e::addSuppressed)
        throw e
    }
}
