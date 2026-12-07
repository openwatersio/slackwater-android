package io.openwaters.slackwater.android

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test

class OpenDialogTest {
    @get:Rule val compose = createComposeRule()

    /**
     * A first tap that opens nothing, as one landing beside a control that just moved does, is tapped again. The page's
     * own "Set an alert" label, which the dialog's title repeats, does not count as the open dialog.
     */
    @Test fun dialogOpensAfterATapThatOpenedNothing() {
        var taps = 0
        dialog(opensAfter = 1) { taps = it }
        compose.openDialog(hasText("Set an alert")) { compose.onNodeWithText("Set an alert").performClick() }
        compose.onNode(hasText("Set an alert") and hasAnyAncestor(isDialog())).assertExists()
        // A late dialog window can earn a third tap; a page label taken for the dialog would leave none.
        assertTrue("Taps: $taps", taps >= 2)
    }

    @Test fun dialogThatNeverOpensTimesOut() {
        dialog(opensAfter = Int.MAX_VALUE) {}
        assertThrows(ComposeTimeoutException::class.java) {
            compose.openDialog(hasText("Set an alert"), timeoutMillis = 2_000) { compose.onNodeWithText("Set an alert").performClick() }
        }
    }

    private fun dialog(opensAfter: Int, tapped: (Int) -> Unit) {
        compose.setContent {
            var open by remember { mutableStateOf(false) }
            var taps by remember { mutableIntStateOf(0) }
            Column {
                TextButton(onClick = { taps++; tapped(taps); if (taps > opensAfter) open = true }) { Text("Set an alert") }
            }
            if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text("Set an alert") },
                confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } })
        }
    }
}
