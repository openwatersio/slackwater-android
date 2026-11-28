package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationSeries
import io.openwaters.slackwater.android.core.station.provider
import io.openwaters.slackwater.android.core.station.series
import io.openwaters.slackwater.android.stations.StationListModel
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Detail §11: each Nearby card names its kind and provider. The two Maizuru gauges sit about 6.9 km apart, one from
 * JMA and one from TICON-4; without the provider their cards read alike.
 */
class NearbyProviderTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val model get() = StationListModel.get(context)

    private fun awaitCatalog() = compose.waitUntil(60_000) { model.catalog.value != null }

    /** The caption under [neighbour]'s own card, on [id]'s page. */
    private fun captionOf(id: String, neighbour: String): String {
        awaitCatalog()
        val station = requireNotNull(model.catalog.value?.byId?.get(StationId(id)))
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) { DetailRelated(station, null, model, {}, nearby = true) }
        }
        val tag = "nearby-kind-$neighbour"
        compose.waitUntil(60_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        return compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString()
    }

    @Test fun theJmaGaugeShowsItsTiconNeighbourByProvider() {
        val caption = captionOf("jma/MZ", "ticon/maizuru-hd24-jpn-jodc_jcg")
        assertTrue(caption, caption.startsWith("Tide · TICON-4 · "))
    }

    @Test fun theTiconGaugeShowsItsJmaNeighbourByProvider() {
        val caption = captionOf("ticon/maizuru-hd24-jpn-jodc_jcg", "jma/MZ")
        assertTrue(caption, caption.startsWith("Tide · JMA · "))
    }

    /** Each kind label, on the stations the iOS reference pins it with. */
    @Test fun eachKindOfStationGetsItsLabel() {
        awaitCatalog()
        val byId = requireNotNull(model.catalog.value).byId
        val expected = mapOf("noaa/9449880" to "Tide · NOAA", "jma/MZ" to "Tide · JMA", "current:noaa/PUG1744" to "Current · NOAA",
            "chs-victoria" to "Tide · CHS", "chs-active-pass" to "Current · CHS")
        val stations = expected.keys.map { requireNotNull(byId[StationId(it)]) { it } }
        compose.setContent { Column { stations.forEach { Text(kindLabel(it), Modifier.testTag("kind-${it.id.value}")) } } }
        for ((id, label) in expected) compose.onNodeWithTag("kind-$id").assertTextEquals(label)
    }

    /** Every current is NOAA's or CHS's, the only current labels the catalog translates. */
    @Test fun everyBundledCurrentIsNoaaOrChs() {
        awaitCatalog()
        val other = requireNotNull(model.catalog.value).byId.values
            .filter { it.series == StationSeries.Current && it.provider() != "NOAA" && it.provider() != "CHS" }
            .map { it.id.value }
        assertTrue(other.take(5).toString(), other.isEmpty())
    }

    /** A new source in the catalog needs a provider name; a bare id prefix is not one. */
    @Test fun everyBundledStationHasANamedProvider() {
        awaitCatalog()
        val unnamed = requireNotNull(model.catalog.value).byId.values
            .filter { it.provider() == it.id.value.removePrefix("current:").substringBefore('/') }
            .map { it.id.value }
        assertTrue(unnamed.take(5).toString(), unnamed.isEmpty())
    }
}
