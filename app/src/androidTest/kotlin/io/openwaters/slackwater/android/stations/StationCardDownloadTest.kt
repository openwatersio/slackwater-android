package io.openwaters.slackwater.android.stations

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.SlackwaterTheme
import io.openwaters.slackwater.android.core.station.CardCurrentState
import io.openwaters.slackwater.android.core.station.CardReading
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.data.ReadingPreferences
import io.openwaters.slackwater.android.data.ModelKind
import io.openwaters.slackwater.android.data.ModelStore
import io.openwaters.slackwater.android.data.OnlineWindowBlock
import io.openwaters.slackwater.android.data.OnlineWindowStore
import io.openwaters.slackwater.android.data.StoredModel
import io.openwaters.slackwater.android.data.downloaded
import java.time.Instant
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class StationCardDownloadTest {
    @get:Rule val compose = createComposeRule()

    private val station = StationIdentity(StationId("chs-test"), "Test Harbour", "", 48.0, -124.0, StationKind.CanadianTide)

    @Test fun unopenedDownloadExplainsWhatToDoOffline() {
        compose.setContent {
            SlackwaterTheme {
                StationCard(station, null, Instant.EPOCH, ReadingPreferences(),
                    { _, _ -> CardData(CardReading.NotDownloaded, null, false) }, onOpen = null,
                    download = { StationDownloadStatus.NotDownloaded })
            }
        }
        compose.onNodeWithContentDescription("Not downloaded — get back online to download predictions.", substring = true)
            .assertIsDisplayed()
    }

    @Test fun mountedCardShowsAndSpeaksChangesInTheDownloadState() {
        val status = mutableStateOf<StationDownloadStatus?>(null)
        compose.setContent {
            SlackwaterTheme {
                StationCard(station, null, Instant.EPOCH, ReadingPreferences(),
                    { _, _ -> CardData(CardReading.NotDownloaded, null, false) }, onOpen = null, download = { status.value })
            }
        }
        val expected = listOf(
            Triple(StationDownloadStatus.NotDownloaded, "Not downloaded", "Not downloaded — get back online to download predictions."),
            Triple(StationDownloadStatus.Queued, "Queued", "Queued — Canadian predictions download once, then work offline."),
            Triple(StationDownloadStatus.Downloading, "Downloading", "Downloading — Canadian predictions download once, then work offline."),
            Triple(StationDownloadStatus.Offline, "Not downloaded", "Offline — needs a moment of signal. Canadian predictions download once, then work offline."),
            Triple(StationDownloadStatus.Retrying, "Retrying", "Retrying — Slackwater tries again on its own. Canadian predictions download once, then work offline."),
            Triple(StationDownloadStatus.Failed, "Failed", "Station unavailable."),
            Triple(StationDownloadStatus.Expired, "Expired", "Expired"),
            Triple(StationDownloadStatus.DataSaver, "Waiting for an unrestricted network", "Waiting for an unrestricted network"),
        )
        for ((state, label, spoken) in expected) {
            compose.runOnIdle { status.value = state }
            compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithContentDescription(spoken, substring = true).assertIsDisplayed()
        }
        compose.runOnIdle { status.value = StationDownloadStatus.NotQueued }
        compose.onNodeWithText("Not downloaded", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("Predictions are not downloaded.", substring = true).assertIsDisplayed()
    }

    @Test fun provisionalCurrentKeepsItsReadingWhenTheFitIsStillDownloading() {
        val gate = station.copy(kind = StationKind.CanadianCurrent)
        compose.setContent {
            SlackwaterTheme {
                StationCard(gate, null, Instant.EPOCH, ReadingPreferences(), { _, _ ->
                    CardData(CardReading.Current(2.0, CardCurrentState.FLOODING, 90.0, approximate = true),
                        null, approximate = true, partialDownload = true)
                }, onOpen = null, download = { StationDownloadStatus.Downloading })
            }
        }
        compose.onNodeWithText("Downloading", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("~2.0", substring = true, useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun onlineCardExpiresAsSoonAsItPassesTheLastSavedSample() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = StationId("chs-arran-rapids")
        val now = Instant.parse("2026-12-01T20:00:00Z")
        val model = StationListModel.get(context)
        val gate = runBlocking { withTimeout(15_000) { model.catalog.filterNotNull().first().byId.getValue(id) } }
        val models = ModelStore.get(context)
        val previous = runBlocking { models.read(id, ModelKind.ONLINE_WINDOW) }
        check(previous is StoredModel.Missing || previous is StoredModel.Ready)
        val points = (-8..-1).map { downloaded(now.plusSeconds(it * 900L), 2.0, 40.0, 220.0) }
        try {
            runBlocking {
                models.remove(id, ModelKind.ONLINE_WINDOW)
                OnlineWindowStore(models).save(id, OnlineWindowBlock(points, 40.0, 220.0), now)
            }
            val future = runBlocking { model.card(id, now.minusSeconds(10_800), 0.5) }
            assertTrue(future.missingCoverage)
            assertFalse(future.expired)
            val gap = now.plusSeconds(86_400)
            val laterPoints = (4..11).map { downloaded(gap.plusSeconds(it * 900L), 2.0, 40.0, 220.0) }
            runBlocking { OnlineWindowStore(models).save(id, OnlineWindowBlock(laterPoints, 40.0, 220.0), now) }
            assertTrue(runBlocking { model.card(id, gap, 0.5).expired })
            compose.setContent {
                SlackwaterTheme {
                    StationCard(gate, null, now, ReadingPreferences(), { at, threshold -> model.card(id, at, threshold) },
                        onOpen = null)
                }
            }
            compose.waitUntil(15_000) {
                compose.onAllNodesWithContentDescription("Expired", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Expired", useUnmergedTree = true).assertIsDisplayed()
        } finally {
            runBlocking {
                if (previous is StoredModel.Ready) models.write(id, ModelKind.ONLINE_WINDOW, previous.record)
                else models.remove(id, ModelKind.ONLINE_WINDOW)
            }
        }
    }
}
