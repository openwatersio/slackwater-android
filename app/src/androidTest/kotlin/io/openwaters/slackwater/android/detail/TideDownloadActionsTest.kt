package io.openwaters.slackwater.android.detail

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.data.TideDownloadState
import io.openwaters.slackwater.android.stations.StationListModel
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import org.junit.Rule
import org.junit.Test

class TideDownloadActionsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun failedRequestCanBeRepeated() = verifyFailedEdit(null, R.string.detail_download)
    @Test fun failedCancellationCanBeRepeated() = verifyFailedEdit(TideDownloadState.QUEUED, R.string.alert_cancel)

    private fun verifyFailedEdit(state: TideDownloadState?, button: Int) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = StationListModel.get(context)
        val attempts = AtomicInteger()
        val action: suspend () -> Unit = {
            if (attempts.incrementAndGet() == 1) throw IOException("Unreadable download intent")
        }
        compose.setContent {
            androidx.compose.foundation.layout.Column {
                TideDownloadEdits(state, model::launchEdit, action, action)
            }
        }
        val error = context.getString(R.string.tide_download_edit_failed)
        val control = compose.onNodeWithText(context.getString(button))
        control.performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
        control.performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(error).fetchSemanticsNodes().isEmpty() }
        assertEquals(2, attempts.get())
    }

    @Test fun requestProgressRetryAndCancel() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val status = mutableStateOf<TideDownloadState?>(null)
        var requests = 0
        var cancellations = 0
        compose.setContent {
            androidx.compose.foundation.layout.Column {
                TideDownloadActions(status.value, { requests++ }, { cancellations++ }, waitingPage = true)
            }
        }
        fun button(resource: Int) = compose.onNodeWithText(context.getString(resource))
        button(R.string.detail_download).performClick()
        for ((state, label) in listOf(
            TideDownloadState.QUEUED to R.string.card_download_queued,
            TideDownloadState.WAITING_FOR_NETWORK to R.string.gate_offline,
            TideDownloadState.DATA_SAVER to R.string.tide_download_restricted,
            TideDownloadState.DOWNLOADING to R.string.gate_downloading,
            TideDownloadState.RETRY to R.string.gate_failed,
            TideDownloadState.WAITING_TO_RETRY to R.string.card_download_retrying,
        )) {
            compose.runOnIdle { status.value = state }
            button(label).assertExists()
            if (state == TideDownloadState.DOWNLOADING) {
                compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertExists()
            }
        }
        button(R.string.gate_retry_now).performClick()
        compose.runOnIdle { status.value = TideDownloadState.RETRY }
        button(R.string.table_sheet_retry).performClick()
        button(R.string.alert_cancel).performClick()
        compose.runOnIdle {
            assertEquals(3, requests)
            assertEquals(1, cancellations)
        }
    }

    @Test fun previewNoticeLeadsWithTheMeterAndOneShortLine() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = StationListModel.get(context)
        val status = mutableStateOf(TideDownloadState.DOWNLOADING)
        val retries = AtomicInteger()
        val cancels = AtomicInteger()
        compose.setContent {
            androidx.compose.foundation.layout.Column {
                TidePreviewDownloadNotice(status.value, model::launchEdit, { retries.incrementAndGet() }, { cancels.incrementAndGet() })
            }
        }
        val meter = hasTestTag("chs-download-meter")
        val running = SemanticsMatcher("moves") {
            it.config.getOrElseNullable(SemanticsProperties.ProgressBarRangeInfo) { null } == androidx.compose.ui.semantics.ProgressBarRangeInfo.Indeterminate
        }
        for ((state, label) in listOf(
            TideDownloadState.QUEUED to R.string.tide_download_compact,
            TideDownloadState.DOWNLOADING to R.string.tide_download_compact,
            TideDownloadState.WAITING_FOR_NETWORK to R.string.gate_offline,
            TideDownloadState.DATA_SAVER to R.string.tide_download_restricted,
            TideDownloadState.WAITING_TO_RETRY to R.string.card_download_retrying,
            TideDownloadState.RETRY to R.string.gate_failed,
        )) {
            compose.runOnIdle { status.value = state }
            val text = hasText(context.getString(label))
            compose.onNode(text).assertExists()
            // The meter leads, above the one line; it moves only while the download runs.
            fun top(matcher: SemanticsMatcher) = compose.onNode(matcher).fetchSemanticsNode().positionInRoot.y
            assertTrue("$state: meter above the line", top(meter) < top(text))
            if (state == TideDownloadState.DOWNLOADING) compose.onNode(meter and running).assertExists()
            else compose.onNode(meter and running).assertDoesNotExist()
            // The notice holds no available-through date or "Additional data" sentence; Cancel is always there.
            compose.onNodeWithText("Predictions available through", substring = true).assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.detail_more_data)).assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.alert_cancel)).assertExists()
        }
        // A failed download retries from Try again, one waiting to retry from Retry now.
        compose.onNodeWithText(context.getString(R.string.table_sheet_retry)).performClick()
        compose.runOnIdle { status.value = TideDownloadState.WAITING_TO_RETRY }
        compose.onNodeWithText(context.getString(R.string.gate_retry_now)).performClick()
        compose.onNodeWithText(context.getString(R.string.alert_cancel)).performClick()
        compose.waitUntil(5_000) { retries.get() == 2 && cancels.get() == 1 }
    }

    @Test fun aPreviewNoticeEditThatCannotBeSavedSaysSo() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = StationListModel.get(context)
        val attempts = AtomicInteger()
        val action: suspend () -> Unit = { if (attempts.incrementAndGet() == 1) throw IOException("Unreadable download intent") }
        compose.setContent {
            androidx.compose.foundation.layout.Column { TidePreviewDownloadNotice(TideDownloadState.RETRY, model::launchEdit, action, action) }
        }
        val error = context.getString(R.string.tide_download_edit_failed)
        val retry = compose.onNodeWithText(context.getString(R.string.table_sheet_retry))
        retry.performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
        retry.performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(error).fetchSemanticsNodes().isEmpty() }
        assertEquals(2, attempts.get())
    }

    @Test fun aNarrowNoticeWrapsItsButtonsRatherThanSqueezeTheLine() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = StationListModel.get(context)
        // A 320 dp phone's content width at double text size, with both of a waiting download's buttons.
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                androidx.compose.ui.unit.Density(androidx.compose.ui.platform.LocalDensity.current.density, 2f)) {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.width(288.dp)) {
                    TidePreviewDownloadNotice(TideDownloadState.WAITING_TO_RETRY, model::launchEdit, {}, {})
                }
            }
        }
        val line = compose.onNodeWithText(context.getString(R.string.card_download_retrying)).fetchSemanticsNode()
        val width = with(compose.density) { line.size.width.toDp() }
        assertTrue("the line keeps its 160 dp: $width", width >= 160.dp - 0.5.dp)
        // Both buttons wrap together under the line, on one row inside the notice.
        val retry = compose.onNodeWithText(context.getString(R.string.gate_retry_now)).fetchSemanticsNode().boundsInRoot
        val cancel = compose.onNodeWithText(context.getString(R.string.alert_cancel)).fetchSemanticsNode().boundsInRoot
        val box = compose.onNodeWithTag("chs-download-notice").fetchSemanticsNode().boundsInRoot
        assertTrue("buttons under the line", retry.top >= line.boundsInRoot.bottom && cancel.top >= line.boundsInRoot.bottom)
        assertEquals("buttons share a row", retry.top, cancel.top, 1f)
        assertTrue("buttons inside the notice", retry.left >= box.left && cancel.right <= box.right + 0.5f)
    }
}
