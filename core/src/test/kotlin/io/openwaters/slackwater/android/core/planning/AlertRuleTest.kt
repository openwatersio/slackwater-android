package io.openwaters.slackwater.android.core.planning

import io.openwaters.slackwater.android.core.station.*
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class AlertRuleTest {
    private val old = StationId("historic")
    private val target = StationIdentity(StationId("live"), "Harbour", "", 0.0, 0.0, StationKind.Tide)
    private fun successor(shift: Double?) = StationResolution.Successor(old, StationResolution.Live(target), shift)

    @Test fun editorLeadAndOnceExpiryAfterTheMomentsMinute() {
        val now = Instant.parse("2026-07-01T12:00:00Z")
        val once = AlertRule.forEditor(old, AlertTrigger.Slack, now)
        val repeating = AlertRule(stationId = old, trigger = AlertTrigger.Slack)
        assertEquals(1800L, once.leadSeconds)
        assertEquals(0L, repeating.leadSeconds)
        val resolved = mapOf(once.id to RuleResolution(emptyList()), repeating.id to RuleResolution(emptyList()))
        assertTrue(expiredRuleIds(listOf(once, repeating), resolved, now.plusSeconds(59)).isEmpty())
        assertEquals(setOf(once.id), expiredRuleIds(listOf(once, repeating), resolved, now.plusSeconds(60)))
        assertTrue(expiredRuleIds(listOf(repeating), resolved, Instant.MAX).isEmpty())
    }

    @Test fun aOnceRuleWaitsForTheEventItResolvedTo() {
        // Alerts §6: a height pressed at 14:50 whose rounded height is crossed at 14:53 is still delivered at 14:53.
        val pressed = Instant.parse("2026-07-01T14:50:00Z")
        val crossing = pressed.plusSeconds(180)
        val rule = AlertRule(stationId = old, trigger = AlertTrigger.TideCrossing(1.2, true), once = pressed)
        val event = AlertOccurrence(rule.id, crossing, crossing)
        val ahead = mapOf(rule.id to RuleResolution(listOf(event), selectionAhead = true))
        assertTrue(expiredRuleIds(listOf(rule), ahead, crossing).isEmpty())
        val passed = mapOf(rule.id to RuleResolution(emptyList()))
        assertEquals(setOf(rule.id), expiredRuleIds(listOf(rule), passed, crossing.plusSeconds(60)))
    }

    @Test fun heldReviewedAndWaitingRulesAreKeptForSixHoursAfterTheirMoment() {
        val moment = Instant.parse("2026-07-01T14:50:00Z")
        val window = AlertRule(stationId = old, trigger = AlertTrigger.SlackWindowOpens, once = moment)
        val later = moment.plus(AlertRule.ONCE_REACH)
        for (state in listOf(RuleState.HELD, RuleState.REVIEW_DUE, RuleState.NO_SLACK, RuleState.UNAVAILABLE)) {
            val resolved = mapOf(window.id to RuleResolution(emptyList(), state))
            assertTrue(state.name, expiredRuleIds(listOf(window), resolved, later).isEmpty())
            assertEquals(state.name, setOf(window.id), expiredRuleIds(listOf(window), resolved, later.plusSeconds(1)))
        }
        val review = window.copy(enabled = false, slackNeedsReview = true)
        assertTrue(expiredRuleIds(listOf(review), emptyMap(), later).isEmpty())
        // A switched-off window alert is kept as well; any other switched-off one-time rule goes at its moment.
        assertTrue(expiredRuleIds(listOf(window.copy(enabled = false)), emptyMap(), later).isEmpty())
        val tide = AlertRule(stationId = old, trigger = AlertTrigger.TideExtreme(false), once = moment, enabled = false)
        assertEquals(setOf(tide.id), expiredRuleIds(listOf(tide), emptyMap(), moment.plusSeconds(60)))
    }

    @Test fun aWindowAlertIsHeldAcrossAComfortCurrentChange() {
        val moment = Instant.parse("2026-07-01T14:50:00Z")
        val chosenOn = AlertRule(stationId = old, trigger = AlertTrigger.SlackWindowOpens, once = moment)
        assertNull(chosenOn.heldState(0.5, moment))
        assertEquals(RuleState.HELD, chosenOn.heldState(0.0, moment.minusSeconds(3600)))
        assertEquals(RuleState.HELD, chosenOn.heldState(0.0, moment.plusSeconds(3600)))
        val chosenOff = chosenOn.copy(windowWasOff = true)
        assertNull(chosenOff.heldState(0.0, moment))
        assertEquals(RuleState.HELD, chosenOff.heldState(0.5, moment.minusSeconds(60)))
        assertEquals(RuleState.REVIEW_DUE, chosenOff.heldState(0.5, moment))
        assertNull(chosenOn.copy(once = null).heldState(0.0, moment))
        assertNull(AlertRule(stationId = old, trigger = AlertTrigger.Slack, once = moment).heldState(0.0, moment))
    }

    @Test fun savingSettlesReviewAndRecordsTheSettingAWindowWasChosenUnder() {
        val moment = Instant.parse("2026-07-01T14:50:00Z")
        val rule = AlertRule(stationId = old, trigger = AlertTrigger.SlackWindowOpens, once = moment)
        assertFalse(rule.saved(0.5, null).windowWasOff)
        assertTrue(rule.saved(0.0, null).windowWasOff)
        // An edit that keeps the window keeps the setting it was chosen under, so a held alert stays held.
        assertFalse(rule.copy(leadSeconds = 900).saved(0.0, rule).windowWasOff)
        assertTrue(rule.copy(once = moment.plusSeconds(600)).saved(0.0, rule).windowWasOff)
        val reviewed = rule.copy(windowWasOff = true, slackNeedsReview = true, reviewNotified = true, enabled = false)
        val settled = reviewed.copy(enabled = true).saved(0.5, reviewed)
        assertFalse(settled.slackNeedsReview || settled.reviewNotified || settled.windowWasOff)
        assertTrue(reviewed.copy(enabled = true).saved(0.0, reviewed).windowWasOff)
        val tide = AlertRule(stationId = old, trigger = AlertTrigger.TideExtreme(false), once = moment)
        assertFalse(tide.saved(0.0, null).windowWasOff)
    }

    @Test fun heightUsesDatumShiftAndUnknownDatumRequiresReview() {
        val trigger = AlertTrigger.TideCrossing(2.5, false)
        val rule = AlertRule(stationId = old, trigger = trigger)
        val moved = rule.copy(stationId = target.id)
        assertEquals(moved.copy(trigger = trigger.copy(heightM = 1.75)), rule.onSuccessor(successor(-0.75)))
        assertEquals(moved.copy(enabled = false, heightNeedsReview = true), rule.onSuccessor(successor(null)))
        val extreme = rule.copy(trigger = AlertTrigger.TideExtreme(high = true))
        assertEquals(extreme.copy(stationId = target.id), extreme.onSuccessor(successor(null)))
    }
}
