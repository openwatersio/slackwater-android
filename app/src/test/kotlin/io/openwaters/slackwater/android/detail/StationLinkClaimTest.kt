package io.openwaters.slackwater.android.detail

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class StationLinkClaimTest {
    private val android = "http://schemas.android.com/apk/res/android"
    private fun Element.children(tag: String): List<Element> =
        getElementsByTagName(tag).let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }
    private fun Element.android(name: String) = getAttributeNS(android, name)

    private val manifest = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
        .parse(File("src/main/AndroidManifest.xml")).documentElement
    private val viewFilters = manifest.children("intent-filter").filter { filter ->
        filter.children("action").any { it.android("name") == "android.intent.action.VIEW" }
    }

    @Test fun onlyTheWebsiteFiltersAreVerifiedAndTheyHoldNothingElse() {
        val verified = viewFilters.filter { it.android("autoVerify") == "true" }
        assertEquals(listOf("StationLinks", "StationLinksByPrefix").map { ".$it" }, verified.map { (it.parentNode as Element).android("name") })
        for (filter in verified) {
            assertEquals(setOf("android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"),
                filter.children("category").map { it.android("name") }.toSet())
            // Android 11 and earlier verify nothing when a verified filter also carries another scheme or an unverifiable host.
            assertEquals(setOf("https" to "slackwater.xyz"), filter.children("data").map { it.android("scheme") to it.android("host") }.toSet())
        }
        // Every web host in any filter is verified, so a host outside the verified filters could fail the lot.
        val elsewhere = (viewFilters - verified.toSet()).flatMap { it.children("data") }
        assertEquals(emptyList<String>(), elsewhere.map { it.android("scheme") }.filter { it == "http" || it == "https" })
    }

    @Test fun everyClaimedPathIsUnderAStationRootAndTheAliasesSplitAtApi31() {
        val claims = viewFilters.filter { it.android("autoVerify") == "true" }.associate { filter ->
            (filter.parentNode as Element).android("enabled") to filter.children("data").map {
                it.android("pathAdvancedPattern").ifEmpty { it.android("pathPrefix") }
            }
        }
        // A data element with no path attribute claims every page on the host.
        assertEquals(mapOf(
            "@bool/station_links_by_pattern" to listOf("/tides/[^/][^/][^/].*", "/currents/[^/][^/][^/].*"),
            "@bool/station_links_by_prefix" to listOf("/tides/", "/currents/"),
        ), claims)
        fun bools(folder: String) = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/$folder/station_links.xml")).documentElement.children("bool")
            .associate { it.getAttribute("name") to it.textContent.toBoolean() }
        assertEquals(mapOf("station_links_by_pattern" to false, "station_links_by_prefix" to true), bools("values"))
        assertEquals(mapOf("station_links_by_pattern" to true, "station_links_by_prefix" to false), bools("values-v31"))
    }

    @Test fun theBrowserIsTheDefaultWhenItTakesWebPagesAndNeverThisApp() {
        val self = "io.openwaters.slackwater.android"
        assertEquals(listOf("firefox", "chrome"), browserPackages("firefox", listOf("chrome", "firefox"), self))
        // With no default set, Android answers with its chooser, which takes no pages itself.
        assertEquals(listOf("chrome", "firefox"), browserPackages("android", listOf("chrome", "firefox"), self))
        assertEquals(listOf("chrome"), browserPackages(null, listOf("chrome", "chrome"), self))
        assertEquals(listOf("chrome"), browserPackages(self, listOf(self, "chrome"), self))
        assertEquals(emptyList<String>(), browserPackages(self, listOf(self), self))
        assertEquals(emptyList<String>(), browserPackages("android", emptyList(), self))
    }

    @Test fun theManifestAsksToSeeTheAppsThatTakeWebPages() {
        // Without it Android 11 and later hide every browser from the app, and no link could be handed over.
        val asked = manifest.children("queries").flatMap { it.children("intent") }.map { intent ->
            Triple(intent.children("action").map { it.android("name") }, intent.children("category").map { it.android("name") },
                intent.children("data").map { it.android("scheme") to it.android("host") })
        }
        assertEquals(listOf(Triple(listOf("android.intent.action.VIEW"), listOf("android.intent.category.BROWSABLE"), listOf("https" to ""))), asked)
    }
}
