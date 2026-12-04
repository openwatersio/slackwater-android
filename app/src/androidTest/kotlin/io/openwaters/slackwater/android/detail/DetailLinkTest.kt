package io.openwaters.slackwater.android.detail

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.MainActivity
import io.openwaters.slackwater.android.core.station.StationId
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class DetailLinkTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun shareAtNowAndShareAMomentUseThePublishedStationAndItsOffset() = kotlinx.coroutines.runBlocking {
        val path = "https://slackwater.xyz/tides/friday-harbor"
        val event = Instant.parse("2026-11-06T16:00:37Z")
        val records = DetailRecords(context.assets)
        assertEquals(path, detailShareLink(path, null, event, ZoneId.of("America/Los_Angeles")))
        assertEquals(path, detailShareLink(path, event, event.plusSeconds(200), ZoneId.of("UTC")))
        val link = detailShareLink(path, event, event.minusSeconds(201), ZoneId.of("America/Los_Angeles"))
        assertEquals("$path/2026-11-06T08:00-08:00", link)
        assertEquals(StationId("noaa/9449880") to Instant.parse("2026-11-06T16:00:00Z"), records.destination(Uri.parse(link)))
        assertNull(records.destination(Uri.parse("$path/not-a-time")))
        assertEquals(StationId("noaa/9449880") to null, records.destination(Uri.parse("https://slackwater.xyz:443/tides/friday-harbor")))
        assertTrue(isWebsiteLink(Uri.parse("https://slackwater.xyz:443/tides/us/")))
        assertFalse(isWebsiteLink(Uri.parse("https://slackwater.xyz.example.com/tides/us/")))
        assertFalse(isWebsiteLink(Uri.parse("http://slackwater.xyz/tides/us/")))
        assertEquals(StationId("kartverket/AES") to null, records.destination(Uri.parse("https://slackwater.xyz/tides/aalesund")))
        assertEquals(StationId("chs-malibu-rapids") to null, records.destination(Uri.parse("https://slackwater.xyz/currents/malibu-rapids")))
        assertEquals(StationId("current:noaa/CHB9904") to null, records.destination(Uri.parse("https://slackwater.xyz/currents/0-15-nm-wsw-of-pier-no-2")))
    }

    @Test fun internalLinksResolveEveryBundledIdentity() = kotlinx.coroutines.runBlocking {
        val catalog = io.openwaters.slackwater.android.data.BundledStationCatalog(context.assets)
        val records = DetailRecords(context.assets)
        for (station in catalog.identities()) {
            assertEquals(catalog.resolve(station.id).id to null, records.destination(internalStationLink(station.id)))
        }
        fun asset(name: String) = context.assets.open("slackwater/$name.json").bufferedReader().use { it.readText() }
        for (name in listOf("station-tombstones", "chs-tombstones", "unavailable-stations")) {
            val rows = org.json.JSONArray(asset(name))
            for (i in 0 until rows.length()) {
                val id = StationId(rows.getJSONObject(i).getString("id"))
                assertEquals(catalog.resolve(id).id to null, records.destination(internalStationLink(id)))
            }
        }
        val successors = org.json.JSONObject(asset("station-successors"))
        for (key in successors.keys()) {
            val id = StationId(key)
            assertEquals(catalog.resolve(id).id to null, records.destination(internalStationLink(id)))
        }
        assertEquals("slackwater://station/current%3Anoaa%2FCHB9904",
            internalStationLink(StationId("current:noaa/CHB9904")).toString())
        assertEquals(StationId("chs-mill-bay") to null, records.destination(internalStationLink(StationId("noaa/8218617"))))
        assertEquals(StationId("chs-aulatsivik-point") to null, records.destination(internalStationLink(StationId("chs-aulatsivik-point"))))
        assertNull(records.destination(internalStationLink(StationId("no-such-station"))))
        assertNull(records.destination(Uri.parse("slackwater://station/")))
        assertNull(records.destination(Uri.parse("slackwater://other/noaa/9449880")))
    }

    @Test fun implicitStationLinkOpensAndAnUnknownInternalIdLeavesItInPlace() {
        val uri = internalStationLink(StationId("noaa/9449880"))
        val intent = Intent(Intent.ACTION_VIEW, uri).setPackage(context.packageName)
        assertEquals(MainActivity::class.java.name, intent.resolveActivity(context.packageManager)?.className)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            compose.waitUntil(60_000) { compose.onAllNodesWithTag("detailTimeline").fetchSemanticsNodes().isNotEmpty() }
            scenario.onActivity { activity ->
                val next = Intent(Intent.ACTION_VIEW, internalStationLink(StationId("noaa/9447130")))
                InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, next)
                val unknown = Intent(Intent.ACTION_VIEW, internalStationLink(StationId("unknown")))
                InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, unknown)
            }
            compose.waitUntil(10_000) {
                var settled = false
                scenario.onActivity { settled = !it.linkPending }
                settled
            }
            compose.onNodeWithText("This station link could not be opened.").assertDoesNotExist()
            scenario.onActivity {
                assertEquals(internalStationLink(StationId("noaa/9447130")), it.intent.data)
                // ActivityScenario identifies its activity by the original launch intent during teardown.
                it.intent = intent
            }
        }
    }

    @Test fun datedLinkLaunchesTheStationAtItsLocalTime() {
        val uri = Uri.parse("https://slackwater.xyz/tides/friday-harbor/2026-11-06T08:00-08:00")
        ActivityScenario.launch<MainActivity>(Intent(Intent.ACTION_VIEW, uri, context, MainActivity::class.java)).use {
            compose.waitUntil(60_000) { compose.onAllNodesWithTag("detailTimeline").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Friday Harbor").assertIsDisplayed()
            val value = compose.onNodeWithTag("detailTimeline").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            assertTrue("Expected station-local 8 AM for a 16:00 UTC link, got $value", value.contains("8:00"))
            val unknown = Uri.parse("https://slackwater.xyz/tides/unknown-station")
            val country = Uri.parse("https://slackwater.xyz/tides/us/")
            val handed = java.util.concurrent.CopyOnWriteArrayList<Uri>()
            val browser = MainActivity.browser
            try {
                MainActivity.browser = { _, link -> handed += link; true }
                for (link in listOf(unknown, country)) it.onActivity { activity ->
                    InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, Intent(Intent.ACTION_VIEW, link, context, MainActivity::class.java))
                }
                compose.waitUntil(10_000) { handed.size == 2 }
                assertEquals(listOf(unknown, country), handed)
                compose.onNodeWithText("This station link could not be opened.").assertDoesNotExist()
                compose.onNodeWithText("Friday Harbor").assertIsDisplayed()
                MainActivity.browser = { _, _ -> false }
                it.onActivity { activity ->
                    InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, Intent(Intent.ACTION_VIEW, unknown, context, MainActivity::class.java))
                }
                compose.waitUntil(10_000) { compose.onAllNodesWithText("This station link could not be opened.").fetchSemanticsNodes().isNotEmpty() }
            } finally {
                MainActivity.browser = browser
            }
            it.onActivity { activity -> assertEquals(uri, activity.intent.data) }
            compose.onNodeWithText("Close").performClick()
            compose.onNodeWithText("Friday Harbor").assertIsDisplayed()
        }
    }

    @Test fun aLaunchWithAPageTheAppCannotOpenGoesToTheBrowserAndLeavesNothingBehind() {
        val country = Uri.parse("https://slackwater.xyz/currents/ca/bc/")
        val handed = java.util.concurrent.CopyOnWriteArrayList<Uri>()
        val browser = MainActivity.browser
        try {
            MainActivity.browser = { _, link -> handed += link; true }
            ActivityScenario.launch<MainActivity>(Intent(Intent.ACTION_VIEW, country, context, MainActivity::class.java)).use {
                compose.waitUntil(60_000) { it.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
                assertEquals(listOf(country), handed)
            }
            // A recreated activity is restored with the same link and still owes the page to the browser.
            handed.clear()
            MainActivity.browser = { _, link -> handed += link; false }
            ActivityScenario.launch<MainActivity>(Intent(Intent.ACTION_VIEW, country, context, MainActivity::class.java)).use {
                compose.waitUntil(60_000) { handed.size == 1 }
                it.recreate()
                compose.waitUntil(60_000) { handed.size == 2 }
                assertEquals(listOf(country, country), handed)
            }
        } finally {
            MainActivity.browser = browser
        }
    }

    @Test fun theManifestClaimsStationPagesAndOnlyAPatternKeepsCountryPagesOut() {
        fun claimant(url: String) = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
            .setPackage(context.packageName).resolveActivity(context.packageManager)?.className
        val byPattern = android.os.Build.VERSION.SDK_INT >= 31
        val alias = MainActivity::class.java.name.removeSuffix("MainActivity") + if (byPattern) "StationLinks" else "StationLinksByPrefix"
        for (station in listOf("tides/friday-harbor", "tides/friday-harbor/", "tides/friday-harbor/2026-11-06T08:00-08:00",
            "tides/gan", "currents/bar", "currents/flat-point")) {
            assertEquals(station, alias, claimant("https://slackwater.xyz/$station"))
        }
        for (page in listOf("tides/", "tides/us", "tides/us/", "tides/us/pa/", "tides/us/wa/friday-harbor/", "currents/", "currents/ca/bc/")) {
            assertEquals(page, if (byPattern) null else alias, claimant("https://slackwater.xyz/$page"))
        }
        for (other in listOf("https://slackwater.xyz/", "https://slackwater.xyz/tides", "https://slackwater.xyz/about",
            "https://slackwater.xyz/stations/", "http://slackwater.xyz/tides/friday-harbor", "https://example.com/tides/friday-harbor")) {
            assertNull(other, claimant(other))
        }
    }

    @Test fun everyBundledSlugIsLongEnoughForTheManifestPatternToClaim() {
        val slugs = org.json.JSONObject(context.assets.open("slackwater/slugs.json").bufferedReader().use { it.readText() })
        for (kind in listOf("tide", "current")) {
            val current = slugs.getJSONObject(kind).let { group -> group.keys().asSequence().map(group::getString).toList() }
            val former = slugs.getJSONObject("former").optJSONObject(kind)?.keys()?.asSequence()?.toList().orEmpty()
            assertEquals(emptyList<String>(), (current + former).filter { it.length < 3 || '/' in it })
        }
    }

    @Test fun aLinkLaunchedInItsOwnTaskEndsInTheBrowserNotOnAnEmptyTask() {
        val country = Uri.parse("https://slackwater.xyz/tides/us/")
        val browsers = browserIntents(context, country).map { it.`package` }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        context.startActivity(Intent(Intent.ACTION_VIEW, country, context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val device = androidx.test.uiautomator.UiDevice.getInstance(instrumentation)
        try {
            val arrived = device.wait(androidx.test.uiautomator.Until.hasObject(
                androidx.test.uiautomator.By.pkg(java.util.regex.Pattern.compile(browsers.joinToString("|") { java.util.regex.Pattern.quote(it!!) }))), 60_000)
            assertTrue("Expected one of $browsers in front, found ${device.currentPackageName}", arrived)
            // A task left in Recents would hand the page to the browser again when chosen.
            val tasks = context.getSystemService(android.app.ActivityManager::class.java).appTasks
            assertEquals(emptyList<Uri?>(), tasks.map { task -> task.taskInfo?.baseIntent?.data }.filter { link -> link == country })
        } finally {
            // The browser left in front would cover the next test's activity.
            device.pressHome()
        }
    }

    @Test fun theBrowserGivenAPageIsNeverThisApp() {
        val intents = browserIntents(context, Uri.parse("https://slackwater.xyz/tides/us/"))
        assertTrue("Expected the test image's browser", intents.isNotEmpty())
        for (intent in intents) {
            assertNotEquals(context.packageName, intent.`package`)
            assertEquals(intent.`package`, intent.resolveActivity(context.packageManager)?.packageName)
        }
    }
}
