package io.openwaters.slackwater.android.alerts

import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.planning.*
import io.openwaters.slackwater.android.core.station.StationId
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class AlertStatusTest {
    private val now = Instant.parse("2026-07-01T12:00:00Z")
    private val rule = AlertRule(stationId = StationId("current/pass"), trigger = AlertTrigger.SlackWindowOpens, once = now)
    private val allowed = AlarmAccess(notificationsAllowed = true, exactAllowed = true)
    private fun plan(vararg states: Pair<AlertRule, RuleState>, through: Instant? = null) = DeliveryPlan(
        now, emptyList(), listOfNotNull(through?.let { AlertOccurrence(rule.id, it, it) }), emptyList(),
        states.associate { (r, s) -> r.id to s },
    )
    private fun status(rule: AlertRule, plan: DeliveryPlan?, premium: Boolean = true, access: AlarmAccess = allowed) =
        alertStatus(rule, plan, premium, access).text

    @Test fun theAlertsScreenExplainsHeldReviewedAndSlacklessCurrentAlerts() {
        assertEquals(R.string.reminder_window_off, status(rule, plan(rule to RuleState.HELD)))
        // Saved while Off and held once a comfort current is set again.
        val chosenOff = rule.copy(windowWasOff = true)
        assertEquals(R.string.reminder_review, status(chosenOff, plan(chosenOff to RuleState.HELD)))
        assertEquals(R.string.reminder_no_slack, status(rule, plan(rule to RuleState.NO_SLACK)))
        val review = rule.copy(enabled = false, slackNeedsReview = true)
        assertEquals(R.string.reminder_review, status(review, null, premium = false))
    }

    @Test fun statusesFollowTheContractsOrder() {
        val held = plan(rule to RuleState.HELD)
        assertEquals(R.string.reminder_datum_changed, status(rule.copy(heightNeedsReview = true, slackNeedsReview = true), held))
        assertEquals(R.string.reminder_status_off, status(rule.copy(enabled = false), held))
        val waiting = plan(rule to RuleState.UNAVAILABLE)
        assertEquals(R.string.reminder_status_off, status(rule.copy(enabled = false), waiting))
        assertEquals(R.string.alert_waiting_station, status(rule, waiting, premium = false))
        assertEquals(R.string.reminder_notifications_premium, status(rule, held, premium = false))
        assertEquals(R.string.reminder_notifications_blocked, status(rule, held, access = allowed.copy(notificationsAllowed = false)))
        assertEquals(R.string.reminder_no_scheduled, status(rule, plan()))
        val through = alertStatus(rule, plan(through = now.plusSeconds(60)), true, allowed)
        assertEquals(R.string.reminder_through, through.text)
        assertEquals(now.plusSeconds(60), through.through)
    }
}
