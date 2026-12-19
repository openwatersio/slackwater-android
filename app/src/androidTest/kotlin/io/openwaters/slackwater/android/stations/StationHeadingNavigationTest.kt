package io.openwaters.slackwater.android.stations

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.station.Coordinate
import io.openwaters.slackwater.android.core.station.LocationFix
import io.openwaters.slackwater.android.core.station.LocationPermission
import io.openwaters.slackwater.android.core.station.LocationSlot
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.data.BundledStationCatalog
import io.openwaters.slackwater.android.data.UserStateStore
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class StationHeadingNavigationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun eachSectionHasOneHeadingInListOrderAndCardsHaveNone() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val file = File.createTempFile("heading-places", ".preferences_pb", context.cacheDir).apply { delete() }
        val fix = LocationFix(Coordinate(37.80, -122.46), accuracyMetres = 10.0, elapsedRealtimeMillis = 0)
        val location = LocationRepository(object : FixSource {
            override fun permission() = LocationPermission.PRECISE
            override fun lastKnown() = listOf(fix)
            override suspend fun current() = fix
        }) { 0L }
        try {
            val places = UserStateStore.open(file, BundledStationCatalog(context.assets), scope)
            runBlocking {
                places.setFavorite(StationId("noaa/9449880"), true)
                places.recordVisit(StationId("noaa/8443970"))
                location.refresh()
            }
            val model = StationListModel(context, location = location, scope = scope, places = places)
            compose.setContent {
                // A lazy item can get a new semantics ID when it re-enters the viewport.
                // Compose the whole fixture together so each heading is counted in one tree.
                Box(Modifier.requiredHeight(4000.dp)) {
                    StationListScreen(model, {}, {}, {}, Instant.parse("2026-12-01T12:00:00Z"), onAsk = {})
                }
            }
            val titles = linkedMapOf(
                "location-heading" to R.string.list_my_location,
                "favorite-heading" to R.string.list_favorites,
                "near-heading" to R.string.list_near_me,
                "recent-heading" to R.string.list_recents,
            )
            val list = compose.onNode(SemanticsMatcher("station list") { node ->
                SemanticsProperties.IndexForKey in node.config && node.config[SemanticsProperties.IndexForKey]("footer") >= 0
            })
            compose.waitUntil(30_000) {
                model.state.value?.let { it.slot is LocationSlot.Located && it.sections.recents.isNotEmpty() } == true
            }
            val indexFor = list.fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
            val indices = titles.keys.map(indexFor)
            assertEquals(indices.sorted(), indices)
            val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
            compose.onNodeWithTag("footerSettings").assertExists()
            val seen = compose.onAllNodes(heading, useUnmergedTree = true).fetchSemanticsNodes().map {
                it.config[SemanticsProperties.ContentDescription].single()
            }
            assertEquals(titles.values.map(context::getString), seen)
        } finally {
            scope.cancel()
            file.delete()
        }
    }
}
