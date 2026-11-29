package io.openwaters.slackwater.android.detail

import android.content.res.Configuration
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

/** The subject and body a report's mailto carries, after checking it is addressed to support. */
internal fun reportFields(mail: Uri): Pair<String, String> {
    assertEquals("mailto", mail.scheme)
    val (address, query) = mail.encodedSchemeSpecificPart.split('?', limit = 2)
    assertEquals(SUPPORT_EMAIL, address)
    val fields = query.split('&').associate { it.substringBefore('=') to Uri.decode(it.substringAfter('=')) }
    assertEquals(setOf("subject", "body"), fields.keys)
    return fields.getValue("subject") to fields.getValue("body")
}

/** Detail §10.2 and §13: the report mail opens with a prompt and "— details —", in the mail and in the copied text. */
class ProblemReportTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resources = context.createConfigurationContext(
        Configuration(context.resources.configuration).apply { setLocale(Locale.US) }).resources
    private val zone = ZoneId.of("America/Los_Angeles")
    private val station = StationIdentity(StationId("noaa/9447130"), "Seattle", "WA", 47.6, -122.3, StationKind.Tide,
        timezone = zone.id)
    private val now = Instant.ofEpochSecond(1_789_000_000)
    private val link = "https://slackwater.xyz/s/seattle?t=1789129600"

    private fun body(kind: ReportKind, moment: Instant? = null, link: String? = this.link, at: StationIdentity = station) =
        reportBody(resources, kind, at, moment, link, "1.0 (7)", zone, clock24 = false, now = now)

    @Test fun bodyOpensWithThePromptThenTheDetailsHeading() {
        val selected = now.plusSeconds(36 * 3600L)
        assertEquals(listOf(
            "(Tell us what you saw — what the water was doing, and when.)", "", "",
            "— details —",
            "Station: Seattle (noaa/9447130)",
            "Moment: " + reportMoment(resources, selected, zone, clock24 = false),
            "Link: $link",
            "App: 1.0 (7)",
        ), body(ReportKind.HEIGHT, selected).lines())
    }

    @Test fun everyMenuKindAsksWhatTheWaterWasDoing() {
        for (kind in ReportKind.menu) assertTrue(kind.name, body(kind).startsWith(resources.getString(R.string.detail_report_prompt) + "\n\n\n— details —\n"))
    }

    /** The online gate's honesty page has no selected moment, so the report carries the time it is sent. */
    @Test fun withoutASelectedMomentTheReportCarriesTheTimeSent() {
        assertTrue(body(ReportKind.HEIGHT).lines().contains("Moment: " + reportMoment(resources, now, zone, clock24 = false)))
    }

    @Test fun momentNamesTheYearAndZone() {
        val moment = reportMoment(resources, Instant.ofEpochSecond(1_789_605_360), zone, clock24 = false)
        assertTrue(moment, moment.startsWith("Sep 16, 2026 · 5:36"))
        assertTrue(moment, moment.endsWith("PM PDT"))
    }

    /** The chart follows the device's 24-hour setting, so the report names the clock the reporter was reading. */
    @Test fun momentFollowsTheTwentyFourHourSetting() {
        assertEquals("Sep 16, 2026 · 17:36 PDT", reportMoment(resources, Instant.ofEpochSecond(1_789_605_360), zone, clock24 = true))
    }

    @Test fun unavailableReportAsksForAContactAndCarriesNoMoment() {
        val lines = body(ReportKind.UNAVAILABLE, now, link = null).lines()
        assertEquals("(Tell us what you know — who runs this gauge, a contact there, or anything about how its data is licensed.)", lines[0])
        assertEquals("— details —", lines[3])
        assertFalse(lines.toString(), lines.any { it.startsWith("Moment:") || it.startsWith("Link:") })
        assertEquals("I can help with an unavailable station", resources.getString(ReportKind.UNAVAILABLE.subject))
    }

    @Test fun mailCarriesTheWholeBodyAndCopiedTextLeadsWithTheSubject() {
        val subject = resources.getString(ReportKind.LOCATION.subject)
        val text = body(ReportKind.LOCATION, at = station.copy(name = "Wreck & Ruin?a=b+c"))
        assertEquals(subject to text, reportFields(reportMailUri(subject, text)))
        assertTrue(text.contains("Station: Wreck & Ruin?a=b+c (noaa/9447130)"))
        assertEquals(listOf(subject, "", resources.getString(R.string.detail_report_prompt)),
            reportClipboard(subject, text).lines().take(3))
    }
}
