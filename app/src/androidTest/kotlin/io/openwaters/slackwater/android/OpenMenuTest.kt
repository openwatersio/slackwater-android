package io.openwaters.slackwater.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test

class OpenMenuTest {
    @get:Rule val compose = createComposeRule()

    /**
     * A first tap that leaves the menu shut, as one landing beside a button that just moved does, is tapped again. A
     * label on the page that matches the item does not count as the open menu.
     */
    @Test fun menuOpensAfterATapThatOpenedNothing() {
        var chosen = 0
        menu(opensAfter = 1) { chosen++ }
        compose.openMenu(hasText("Feedback"), hasText("Item")).performClick()
        compose.waitForIdle()
        assertEquals(1, chosen)
    }

    @Test fun menuThatNeverOpensTimesOut() {
        menu(opensAfter = Int.MAX_VALUE) {}
        assertThrows(ComposeTimeoutException::class.java) { compose.openMenu(hasText("Feedback"), hasText("Item"), timeoutMillis = 2_000) }
    }

    private fun menu(opensAfter: Int, choose: () -> Unit) {
        compose.setContent {
            var open by remember { mutableStateOf(false) }
            var taps by remember { mutableIntStateOf(0) }
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Item")
                Box {
                    TextButton(onClick = { if (++taps > opensAfter) open = true }) { Text("Feedback") }
                    DropdownMenu(open, { open = false }) {
                        DropdownMenuItem(text = { Text("Item") }, onClick = { choose(); open = false })
                    }
                }
            }
        }
    }
}
