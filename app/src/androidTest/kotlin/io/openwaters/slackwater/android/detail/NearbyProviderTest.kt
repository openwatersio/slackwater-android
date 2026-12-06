package io.openwaters.slackwater.android.detail

import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.width
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.WaterColors
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationSeries
import io.openwaters.slackwater.android.core.station.provider
import io.openwaters.slackwater.android.core.station.coordinate
import io.openwaters.slackwater.android.core.station.place
import io.openwaters.slackwater.android.core.station.rankByDistance
import io.openwaters.slackwater.android.core.station.series
import io.openwaters.slackwater.android.data.UserStateStore
import io.openwaters.slackwater.android.stations.RemovedStation
import io.openwaters.slackwater.android.stations.ReplacementChooser
import io.openwaters.slackwater.android.stations.StationChooser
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
 * Detail §11 and list §6: each chooser card names its kind and provider, each Nearby card its kind alone with its
 * distance and bearing (#305), and the card speaks it. The two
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

    private fun revealChooserCard(tag: String) {
        spoken(tag)
        compose.onNodeWithTag(tag).performScrollTo()
    }

    private fun revealChooserPin(id: String): SemanticsNodeInteraction {
        val tag = "chooser-pin-$id"
        compose.waitUntil(30_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
        return compose.onNodeWithTag(tag).also {
            val scrolls = hasTestTag(tag) and hasAnyAncestor(hasTestTag("chooser-choices"))
            if (compose.onAllNodes(scrolls).fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithTag("chooser-map").performScrollTo()
            }
        }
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

    @Test fun theJmaGaugeShowsItsTiconNeighbourByKindDistanceAndBearing() {
        val card = nearbyCard(jma, ticon)
        // The caption is the card's last words: the kind, without its provider (#305), then distance and bearing.
        assertTrue(card, card.endsWith(". Tide, 3.7 nm WSW"))
        // The distance is said once, in the caption, not again with the card's name.
        assertEquals(card, 1, Regex(" nm").findAll(card).count())
        // The kind starts the caption line, and the distance and bearing end it.
        val line = compose.onNode(hasTestTag("station-caption") and hasAnyAncestor(hasTestTag("nearby-station-$ticon")),
            useUnmergedTree = true).getUnclippedBoundsInRoot()
        val end = compose.onNode(hasTestTag("station-caption-end") and hasAnyAncestor(hasTestTag("nearby-station-$ticon")),
            useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals(line.right.value, end.right.value, 0.5f)
        assertTrue("Expected the distance on the kind's line", end.top < line.top + (line.bottom - line.top) / 2)
    }

    @Test fun theTiconGaugeShowsItsJmaNeighbourByKindDistanceAndBearing() {
        val card = nearbyCard(ticon, jma)
        assertTrue(card, card.endsWith(". Tide, 3.7 nm ENE"))
    }

    /** A caption too long for one line puts the distance on the next, still at the end edge. */
    @Test fun aLongCaptionPutsTheDistanceOnTheNextLineAtTheEnd() {
        awaitCatalog()
        val neighbour = station(ticon)
        val preferences = model.readingPreferences.value
        compose.setContent {
            Column(Modifier.testTag("narrow").width(220.dp)) {
                io.openwaters.slackwater.android.stations.StationCard(neighbour, null, Instant.now(), preferences,
                    { time, threshold -> model.card(neighbour.id, time, threshold) }, null, Modifier.testTag("long"),
                    caption = listOf("Gezeiten · TICON-4 · Angezeigt"), captionEnd = "12,4 sm von Alt-Maizuru")
            }
        }
        fun bounds(tag: String) = compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag("long")), useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        val line = bounds("station-caption")
        val end = bounds("station-caption-end")
        assertEquals(line.right.value, end.right.value, 0.5f)
        assertTrue("Expected the distance under the kind", end.top > line.top + 1.dp)
    }

    /** Nearby cards read at the clock the page passes, not at the moment the page opened. */
    @Test fun nearbyCardsReadAtThePagesClock() {
        awaitCatalog()
        val station = station(jma)
        val neighbour = station(ticon)
        val at = Instant.parse("2026-01-15T03:00:00Z")
        val preferences = model.readingPreferences.value
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                io.openwaters.slackwater.android.stations.StationCard(neighbour, null, at, preferences,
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
        assertEquals(reference, spoken("nearby-station-$ticon").substringBeforeLast(". Tide, "))
    }

    /** Both gauges are listed, each by provider, and the one on screen is marked Shown. */
    @Test fun theOtherLocationsChooserNamesEachGaugeByProvider() {
        openChooser(jma)
        revealChooserCard("chooser-station-$ticon")
        val other = spoken("chooser-station-$ticon")
        assertTrue(other, Regex("\\. Tide · TICON-4${fromYou()}$").containsMatchIn(other))
        revealChooserCard("chooser-station-$jma")
        val shown = spoken("chooser-station-$jma")
        assertTrue(shown, Regex("\\. Tide · JMA, Shown${fromYou()}$").containsMatchIn(shown))
    }

    @Test fun theOtherLocationsChooserNamesTheJmaGaugeFromTicon() {
        openChooser(ticon)
        revealChooserCard("chooser-station-$jma")
        val other = spoken("chooser-station-$jma")
        assertTrue(other, Regex("\\. Tide · JMA${fromYou()}$").containsMatchIn(other))
    }

    @Test fun otherLocationsPinsRingAndRevealTheCardWithoutPickingIt() {
        val opened = mutableListOf<StationId>()
        openChooser(jma, opened)
        val ticonPin = revealChooserPin(ticon)
        val jmaPin = compose.onNodeWithTag("chooser-pin-$jma")
        jmaPin.assertIsSelected()
        ticonPin.assertIsNotSelected()
        val east = jmaPin.fetchSemanticsNode().boundsInRoot.center
        val west = ticonPin.fetchSemanticsNode().boundsInRoot.center
        assertTrue("JMA is east and north of TICON", east.x > west.x && east.y < west.y)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            assertTrue(pinRingPixels(jmaPin) > pinRingPixels(ticonPin))
        }
        val ticonLabel = ticonPin.fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        assertTrue(ticonLabel, ticonLabel.startsWith("Maizuru, Nishimaizuru, Tide · TICON-4"))
        ticonPin.performTouchInput { click() }
        compose.onNodeWithTag("chooser-station-$ticon").assertIsDisplayed().assertIsSelected()
        revealChooserPin(ticon)
        ticonPin.assertIsSelected()
        jmaPin.assertIsNotSelected()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            assertTrue(pinRingPixels(ticonPin) > pinRingPixels(jmaPin))
        }
        assertEquals(emptyList<StationId>(), opened)
    }

    @Test fun chooserExplainsWhetherAKnownFixMadeTheShownGaugeClosest() {
        awaitCatalog()
        val nearest = station(jma)
        val other = station(ticon)
        val choices = rankByDistance(listOf(nearest, other), nearest.coordinate)
        val preferences = model.readingPreferences.value
        var shown by mutableStateOf<StationId?>(null)
        var distanceOrigin by mutableStateOf<String?>(null)
        compose.setContent {
            StationChooser("Maizuru", choices, shown, distanceOrigin, model = model, preferences = preferences,
                now = Instant.parse("2026-01-15T03:00:00Z"), onDismiss = {}, onChoose = {})
        }
        compose.onNodeWithText("Choose another station for a different part of the water.").assertIsDisplayed()
        compose.runOnIdle { shown = nearest.id }
        compose.onNodeWithText("Showing Maizuru, Kyoto. Choose another station for a different part of the water.").assertIsDisplayed()
        compose.runOnIdle { distanceOrigin = "you" }
        compose.onNodeWithText("Showing the closest station. Choose another station for a different part of the water.").assertIsDisplayed()
        compose.runOnIdle { shown = other.id }
        compose.onNodeWithText("Showing Maizuru, Nishimaizuru. Choose another station for a different part of the water.").assertIsDisplayed()
    }

    @Test fun chooserFramesStationsAcrossTheAntimeridianTogether() {
        awaitCatalog()
        val west = station(jma).copy(longitude = 179.9)
        val east = station(ticon).copy(longitude = -179.9, latitude = west.latitude)
        val choices = rankByDistance(listOf(west, east), west.coordinate)
        val preferences = model.readingPreferences.value
        compose.setContent {
            StationChooser("Maizuru", choices, west.id, null, model = model, preferences = preferences,
                now = Instant.parse("2026-01-15T03:00:00Z"), onDismiss = {}, onChoose = {})
        }
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("chooser-pin-$ticon").fetchSemanticsNodes().size == 1 }
        val westPin = compose.onNodeWithTag("chooser-pin-$jma").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val eastPin = compose.onNodeWithTag("chooser-pin-$ticon").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("The points frame across the dateline without overlapping", westPin.right < eastPin.left)
    }

    @Test fun overlappingReplacementPinsCanBothBeTapped() {
        awaitCatalog()
        val first = station(jma)
        val second = station(ticon).copy(latitude = first.latitude, longitude = first.longitude)
        val choices = rankByDistance(listOf(first, second), first.coordinate)
        val preferences = model.readingPreferences.value
        compose.setContent {
            StationChooser("Maizuru", choices, first.id, null, model = model, preferences = preferences,
                now = Instant.parse("2026-01-15T03:00:00Z"), onDismiss = {}, onChoose = {})
        }
        val firstPin = compose.onNodeWithTag("chooser-pin-$jma")
        val secondPin = revealChooserPin(ticon)
        secondPin.performTouchInput { click() }
        secondPin.assertIsSelected()
        revealChooserPin(jma).performTouchInput { click() }
        firstPin.assertIsSelected()
    }

    @Test fun aPinBringsAnOffscreenCardIntoViewInTheCompactLayout() {
        awaitCatalog()
        val first = station(jma)
        val other = station(ticon)
        val between = (1..3).map { index ->
            first.copy(id = StationId("fixture/maizuru-$index"), latitude = first.latitude + index * .003)
        }
        val choices = rankByDistance(listOf(first, other) + between, first.coordinate)
        val preferences = model.readingPreferences.value
        val chosen = mutableListOf<StationId>()
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2.5f)) {
                StationChooser("Maizuru", choices, first.id, "you", model = model, preferences = preferences,
                    now = Instant.parse("2026-01-15T03:00:00Z"), onDismiss = {}, onChoose = { chosen += it })
            }
        }
        val header = compose.onNode(hasText("Maizuru") and hasAnyAncestor(hasTestTag("chooser-choices")))
        header.assertIsDisplayed()
        revealChooserPin(ticon)
        compose.onNodeWithTag("chooser-map").performTouchInput { swipeUp() }
        header.assertIsNotDisplayed()
        val pin = revealChooserPin(ticon)
        val card = compose.onNodeWithTag("chooser-station-$ticon")
        card.assertIsNotDisplayed()
        pin.performClick()
        card.assertIsDisplayed().assertIsSelected()
        assertEquals(emptyList<StationId>(), chosen)
        card.performClick()
        assertEquals(listOf(other.id), chosen)
    }

    private fun pinRingPixels(node: SemanticsNodeInteraction): Int {
        val pixels = node.captureToImage().toPixelMap()
        val middle = pixels.width / 2
        return (middle until pixels.width).count { x -> pixels[x, pixels.height / 2] == WaterColors.primary }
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
            revealChooserCard("chooser-station-$ticon")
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
            revealChooserCard("chooser-station-$jma")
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
        compose.onNodeWithText("Old Maizuru").assertIsDisplayed()
        compose.onNodeWithText("Choose a replacement near the removed station.").assertIsDisplayed()
        revealChooserCard("replacement-$jma")
        assertTrue(spoken("replacement-$jma"), spoken("replacement-$jma").endsWith(". Tide · JMA, 0.0 nm from Old Maizuru"))
        val otherPin = revealChooserPin(ticon)
        otherPin.performClick().assertIsSelected()
        assertEquals(emptyList<StationId>(), chosen)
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
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("chooser-pin-$ticon").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("chooser-pin-$ticon").performClick()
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
        val pins = SemanticsMatcher("a chooser pin") {
            it.config.getOrElseNullable(SemanticsProperties.TestTag) { null }?.startsWith("chooser-pin-") == true
        }
        compose.waitUntil(60_000) { compose.onAllNodes(pins).fetchSemanticsNodes().size == 5 }
        val choices = compose.onAllNodes(pins).fetchSemanticsNodes()
        assertEquals(5, choices.size)
        for (pin in choices) {
            val pinLabel = pin.config[SemanticsProperties.ContentDescription].single()
            assertTrue(pinLabel, " nm from " !in pinLabel)
            val id = pin.config[SemanticsProperties.TestTag].removePrefix("chooser-pin-")
            revealChooserCard("replacement-$id")
            val said = spoken("replacement-$id")
            assertTrue(said, " nm from " !in said && Regex("\\. (Tide|Current) · [^,.]+$").containsMatchIn(said))
        }
    }

    /** Each kind label, on the stations the iOS reference pins it with. */
    @Test fun eachKindOfStationGetsItsLabel() {
        awaitCatalog()
        val byId = requireNotNull(model.catalog.value).byId
        val expected = mapOf("noaa/9449880" to "Tide · NOAA", "jma/MZ" to "Tide · JMA", "current:noaa/PUG1744" to "Current · NOAA",
            "chs/07120" to "Tide · CHS", "chs/07527" to "Current · CHS",
            "slackwater/1-malibu" to "Current · Slackwater")
        val stations = expected.keys.map { requireNotNull(byId[StationId(it)]) { it } }
        compose.setContent { Column { stations.forEach { Text(kindLabel(it), Modifier.testTag("kind-${it.id.value}")) } } }
        for ((id, label) in expected) compose.onNodeWithTag("kind-$id").assertTextEquals(label)
    }

    @Test fun everyBundledCurrentHasASupportedProvider() {
        awaitCatalog()
        val other = requireNotNull(model.catalog.value).byId.values
            .filter { it.series == StationSeries.Current && it.provider() !in setOf("NOAA", "CHS", "Slackwater") }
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
