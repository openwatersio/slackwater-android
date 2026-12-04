package io.openwaters.slackwater.android.alerts

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.calendars.localizedStationCalendarTitle
import io.openwaters.slackwater.android.core.planning.AlertRule
import io.openwaters.slackwater.android.core.planning.AlertTrigger
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.data.HeightUnits
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class PublishedTextLocalizationTest {
    private fun german(): Context {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList(Locale.GERMANY))
        }
        return app.createConfigurationContext(config)
    }

    @Test fun englishNotificationKeepsItsStandaloneEventWording() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(app.resources.configuration).apply { setLocales(LocaleList(Locale.US)) }
        val context = app.createConfigurationContext(config)
        assertEquals("High tide", label(context, AlertTrigger.TideExtreme(true)))
        assertEquals("Low tide", label(context, AlertTrigger.TideExtreme(false)))
        assertEquals("Rising past 1.50 m", label(context, AlertTrigger.TideCrossing(1.5, true)))
        assertEquals("Falling past 1.50 m", label(context, AlertTrigger.TideCrossing(1.5, false)))
        assertEquals("Slack window", label(context, AlertTrigger.SlackWindowOpens))
        assertEquals("Lunar eclipse", label(context, AlertTrigger.Eclipse))
    }

    @Test fun aCrossingNotificationSpeaksTheReadersHeightUnit() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(app.resources.configuration).apply { setLocales(LocaleList(Locale.US)) }
        val context = app.createConfigurationContext(config)
        // 8.4 ft as the chart's press stores it.
        val crossing = AlertTrigger.TideCrossing(8.4 * 0.3048, false)
        assertEquals("Falling past 8.4 ft", label(context, crossing, HeightUnits.IMPERIAL))
        assertEquals("Falling past 2.56 m", label(context, crossing, HeightUnits.METRIC))
        assertEquals("Steigt über 4,1 ft", label(german(), AlertTrigger.TideCrossing(1.25, true), HeightUnits.IMPERIAL))
    }

    @Test fun notificationUsesConfiguredLanguageAndDecimalSeparator() {
        val context = german()
        assertEquals("Hochwasser", label(context, AlertTrigger.TideExtreme(true)))
        assertEquals("Niedrigwasser", label(context, AlertTrigger.TideExtreme(false)))
        assertEquals("Max. Flutstrom", label(context, AlertTrigger.CurrentPeak(true)))
        assertEquals("Max. Ebbstrom", label(context, AlertTrigger.CurrentPeak(false)))
        assertEquals("Steigt über 1,25 m", label(context, AlertTrigger.TideCrossing(1.25, true)))
        assertEquals("Fällt unter -1,25 m", label(context, AlertTrigger.TideCrossing(-1.25, false)))
    }

    @Test fun noWindowFallsBackToSlackAndEclipseKeepsItsMeaning() {
        val context = german()
        assertEquals("Stauwasserfenster", label(context, AlertTrigger.SlackWindowOpens))
        assertEquals("Stauwasser", alertNotificationLabel(context, AlertTrigger.SlackWindowOpens, true, HeightUnits.METRIC))
        assertEquals("Stauwasser", label(context, AlertTrigger.Slack))
        assertEquals("Mondfinsternis", label(context, AlertTrigger.Eclipse))
    }

    private fun label(context: Context, trigger: AlertTrigger, units: HeightUnits = HeightUnits.METRIC) =
        alertNotificationLabel(context, trigger, false, units)

    @Test fun quietAlertStatusesUseTheSharedSentences() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(app.resources.configuration).apply { setLocales(LocaleList(Locale.US)) }
        val context = app.createConfigurationContext(config)
        val rule = AlertRule(stationId = StationId("fixture"), trigger = AlertTrigger.Slack)
        val allowed = AlarmAccess(notificationsAllowed = true, exactAllowed = true)
        fun text(candidate: AlertRule = rule, premium: Boolean = true, access: AlarmAccess = allowed) =
            alertStatus(candidate, null, premium, access).format(context) { error("No scheduled date") }

        assertEquals("Set the height again: this place now measures from a different chart datum.",
            text(rule.copy(heightNeedsReview = true)))
        assertEquals("Notifications are Premium", text(premium = false))
        assertEquals("Notifications are off in Settings", text(access = allowed.copy(notificationsAllowed = false)))
        assertEquals("Nothing coming up", text())
    }

    @Test fun calendarDisplayNameUsesStationSeriesWithoutChangingItsName() {
        val context = german()
        val station = StationIdentity(StationId("noaa:test"), "Friday Harbor", "", 48.54, -123.01, StationKind.Tide)
        val english = Configuration(context.resources.configuration).apply { setLocales(LocaleList(Locale.US)) }
        assertEquals("Friday Harbor Tides", localizedStationCalendarTitle(context.createConfigurationContext(english), station))
        assertEquals("Gezeiten von Friday Harbor", localizedStationCalendarTitle(context, station))
        assertEquals("Strömungen bei Friday Harbor", localizedStationCalendarTitle(context, station.copy(kind = StationKind.DerivedGate)))
        // Alerts §5.1: a current-window calendar carries the app's name; a derived gate's slack-time calendar does not.
        val current = station.copy(kind = StationKind.Current)
        assertEquals("Friday Harbor Currents · Slackwater", localizedStationCalendarTitle(context.createConfigurationContext(english), current))
        assertEquals("Strömungen bei Friday Harbor · Slackwater", localizedStationCalendarTitle(context, current))
        assertEquals("Strömungen bei Friday Harbor · Slackwater", localizedStationCalendarTitle(context, station.copy(kind = StationKind.CanadianCurrent)))
        assertNull(localizedStationCalendarTitle(context, station.copy(kind = StationKind.Restricted)))
    }
}
