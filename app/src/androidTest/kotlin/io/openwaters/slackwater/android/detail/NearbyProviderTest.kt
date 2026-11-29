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
import io.openwaters.slackwater.android.core.station.coordinate
import io.openwaters.slackwater.android.core.station.place
import io.openwaters.slackwater.android.core.station.series
import io.openwaters.slackwater.android.data.UserStateStore
import io.openwaters.slackwater.android.stations.RemovedStation
import io.openwaters.slackwater.android.stations.ReplacementChooser
import io.openwaters.slackwater.android.stations.StationListModel
import io.openwaters.slackwater.android.stations.kindLabel
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Detail §11 and list §6: each Nearby and chooser card names its kind and provider, and the card speaks it. The two
 * Maizuru gauges sit about 6.9 km apart and share a name, one from JMA and one from TICON-4, so each lists the other
 * among its Other locations.
 */
class NearbyProviderTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val model get() = StationListModel.get(context)
    private val jma = "jma/MZ"
    private val ticon = "ticon/maizuru-hd24-jpn-jodc_jcg"

    private fun awaitCatalog() = compose.waitUntil(60_000) { model.catalog.value != null }

    private fun station(id: String) = requireNotNull(model.catalog.value?.byId?.get(StationId(id))) { id }

    /** What the card tagged [tag] says, once it is on screen. */
    private fun spoken(tag: String): String {
        compose.waitUntil(60_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        return compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].joinToString()
    }

    /** What [neighbour]'s card says on [id]'s page, Nearby open. */
    private fun nearbyCard(id: String, neighbour: String): String {
        awaitCatalog()
        val station = station(id)
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) { DetailRelated(station, null, model, {}, nearby = true, now = Instant.now()) }
        }
        return spoken("nearby-station-$neighbour")
    }

    /** Opens the Other locations chooser on [id]'s page; [opened] collects the stations it opens. */
    private fun openChooser(id: String, opened: MutableList<StationId> = mutableListOf()) {
        awaitCatalog()
        val station = station(id)
        compose.setContent { Column { DetailRelated(station, null, model, { opened += it }, nearby = false, now = Instant.now()) } }
        compose.waitUntil(60_000) { compose.onAllNodesWithTag("matching-stations").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("matching-stations").performClick()
    }

    /** Puts back the Maizuru choice in [before], or chooses the JMA gauge when there was none. */
    private suspend fun restoreChoice(store: UserStateStore, before: Set<StationId>) {
        val place = station(jma).place
        store.chooseStation(before.firstOrNull { model.catalog.value?.byId?.get(it)?.place == place } ?: StationId(jma))
    }

    /** ", 2.1 nm from you" when the list ranks from a fix, as the chooser then gives distances; nothing otherwise. */
    private fun fromYou(): String =
        if (model.state.value?.sections?.showsDistances == true) ", \\d+(\\.\\d)? nm from you" else ""

    @Test fun theJmaGaugeShowsItsTiconNeighbourByProvider() {
        val card = nearbyCard(jma, ticon)
        // The caption is the card's last words, its bearing after the provider.
        assertTrue(card, card.endsWith(". Tide · TICON-4, WSW"))
    }

    @Test fun theTiconGaugeShowsItsJmaNeighbourByProvider() {
        val card = nearbyCard(ticon, jma)
        assertTrue(card, card.endsWith(". Tide · JMA, ENE"))
    }

    /** Nearby cards read at the clock the page passes, not at the moment the page opened. */
    @Test fun nearbyCardsReadAtThePagesClock() {
        awaitCatalog()
        val station = station(jma)
        val neighbour = station(ticon)
        val at = Instant.parse("2026-01-15T03:00:00Z")
        val preferences = model.readingPreferences.value
        val km = io.openwaters.slackwater.android.core.station.distanceKm(station.coordinate, neighbour.coordinate)
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                io.openwaters.slackwater.android.stations.StationCard(neighbour, km, at, preferences,
                    { time, threshold -> model.card(neighbour.id, time, threshold) }, null, Modifier.testTag("reference"),
                    caption = listOf("caption"))
                DetailRelated(station, null, model, {}, nearby = true, now = at)
            }
        }
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("reference").fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithTag("nearby-station-$ticon").fetchSemanticsNodes().isNotEmpty()
        }
        // Both cards load their curve; the reading and the curve's times must match the one built for [at].
        compose.waitUntil(60_000) { spoken("reference").contains("25-hour") && spoken("nearby-station-$ticon").contains("25-hour") }
        val reference = spoken("reference").substringBeforeLast(". caption")
        assertEquals(reference, spoken("nearby-station-$ticon").substringBeforeLast(". Tide · "))
    }

    /** Both gauges are listed, each by provider, and the one on screen is marked Shown. */
    @Test fun theOtherLocationsChooserNamesEachGaugeByProvider() {
        openChooser(jma)
        val other = spoken("chooser-station-$ticon")
        assertTrue(other, Regex("\\. Tide · TICON-4${fromYou()}$").containsMatchIn(other))
        val shown = spoken("chooser-station-$jma")
        assertTrue(shown, Regex("\\. Tide · JMA, Shown${fromYou()}$").containsMatchIn(shown))
    }

    @Test fun theOtherLocationsChooserNamesTheJmaGaugeFromTicon() {
        openChooser(ticon)
        val other = spoken("chooser-station-$jma")
        assertTrue(other, Regex("\\. Tide · JMA${fromYou()}$").containsMatchIn(other))
    }

    /**
     * Picking the other gauge opens it. A pick saves a namesake choice, and the store can only replace one, so the
     * test puts back the device's earlier Maizuru choice, or the JMA gauge without one.
     */
    @Test fun choosingTheOtherGaugeOpensIt() = runBlocking<Unit> {
        val store = UserStateStore.get(context)
        val before = store.places.first().getOrThrow().chosenIds
        try {
            val opened = mutableListOf<StationId>()
            openChooser(jma, opened)
            compose.waitUntil(60_000) { compose.onAllNodesWithTag("chooser-station-$ticon").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("chooser-station-$ticon").performClick()
            compose.waitUntil(10_000) { opened.isNotEmpty() }
            assertEquals(listOf(StationId(ticon)), opened)
            compose.onAllNodesWithTag("chooser-station-$ticon").assertCountEquals(0)
            withTimeout(10_000) { store.places.first { StationId(ticon) in it.getOrThrow().chosenIds } }
        } finally {
            restoreChoice(store, before)
        }
    }

    /** Picking the station on screen keeps it as the choice and closes the chooser without opening anything. */
    @Test fun choosingTheShownGaugeStaysOnItsPage() = runBlocking<Unit> {
        val store = UserStateStore.get(context)
        val before = store.places.first().getOrThrow().chosenIds
        try {
            val opened = mutableListOf<StationId>()
            openChooser(jma, opened)
            compose.waitUntil(60_000) { compose.onAllNodesWithTag("chooser-station-$jma").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("chooser-station-$jma").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("chooser-station-$jma").fetchSemanticsNodes().isEmpty() }
            assertEquals(emptyList<StationId>(), opened)
            withTimeout(10_000) { store.places.first { StationId(jma) in it.getOrThrow().chosenIds } }
        } finally {
            restoreChoice(store, before)
        }
    }

    /** A removed favorite at the JMA gauge's position: both gauges are among its replacements, each with its provider. */
    @Test fun theReplacementChooserNamesEachGaugeAndItsDistanceFromTheRemovedStation() {
        awaitCatalog()
        val gone = station(jma).copy(id = StationId("jma/removed"), name = "Old Maizuru")
        val preferences = model.readingPreferences.value
        val chosen = mutableListOf<StationId>()
        compose.setContent {
            ReplacementChooser(RemovedStation(gone.id, gone, withdrawnByChs = false), model, preferences,
                Instant.now(), onDismiss = {}, onChoose = { chosen += it })
        }
        assertTrue(spoken("replacement-$jma"), spoken("replacement-$jma").endsWith(". Tide · JMA, 0.0 nm from Old Maizuru"))
        val other = spoken("replacement-$ticon")
        assertTrue(other, Regex("\\. Tide · TICON-4, \\d\\.\\d nm from Old Maizuru$").containsMatchIn(other))
        // The card and its caption are one target: a tap picks that station.
        compose.onNodeWithTag("replacement-$ticon").performClick()
        assertEquals(listOf(StationId(ticon)), chosen)
    }

    /** A removed station with a blank name has no origin to give either. */
    @Test fun aReplacementForABlankNamedStationHasNoDistance() {
        awaitCatalog()
        val gone = station(jma).copy(id = StationId("jma/removed"), name = " ")
        val preferences = model.readingPreferences.value
        compose.setContent {
            ReplacementChooser(RemovedStation(gone.id, gone, withdrawnByChs = false), model, preferences,
                Instant.now(), onDismiss = {}, onChoose = {})
        }
        assertTrue(spoken("replacement-$ticon"), spoken("replacement-$ticon").endsWith(". Tide · TICON-4"))
    }

    /** Without a name for the removed station there is no origin to give, so the caption is the kind alone. */
    @Test fun aReplacementForAnUnknownStationHasNoDistance() {
        awaitCatalog()
        val preferences = model.readingPreferences.value
        compose.setContent {
            ReplacementChooser(RemovedStation(StationId("jma/removed"), null, withdrawnByChs = false), model,
                preferences, Instant.now(), onDismiss = {}, onChoose = {})
        }
        val replacement = SemanticsMatcher("a replacement card") {
            it.config.getOrElseNullable(SemanticsProperties.TestTag) { null }?.startsWith("replacement-") == true
        }
        compose.waitUntil(60_000) { compose.onAllNodes(replacement).fetchSemanticsNodes().isNotEmpty() }
        for (card in compose.onAllNodes(replacement).fetchSemanticsNodes()) {
            val said = card.config[SemanticsProperties.ContentDescription].joinToString()
            assertTrue(said, " nm from " !in said && Regex("\\. (Tide|Current) · [^,.]+$").containsMatchIn(said))
        }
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
