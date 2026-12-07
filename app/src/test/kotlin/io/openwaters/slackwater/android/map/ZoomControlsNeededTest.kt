package io.openwaters.slackwater.android.map

import android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES
import android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT
import android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_BRAILLE
import android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_GENERIC
import android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_HAPTIC
import android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_SPOKEN
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomControlsNeededTest {
    // A password manager reads forms to fill them and performs no gestures.
    private val passwords = EnabledService(FEEDBACK_GENERIC, CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT)

    @Test fun nobodyWhoCanPinchGetsThem() {
        assertFalse(zoomControlsNeeded(false, emptyList(), false))
        assertFalse(zoomControlsNeeded(false, listOf(passwords), false))
    }

    @Test fun screenReadersGestureServicesAndKeyboardsGetThem() {
        assertTrue(zoomControlsNeeded(true, emptyList(), false))
        assertTrue(zoomControlsNeeded(false, listOf(EnabledService(FEEDBACK_SPOKEN or FEEDBACK_HAPTIC, 0)), false))
        assertTrue(zoomControlsNeeded(false, listOf(EnabledService(FEEDBACK_BRAILLE, 0)), false))
        // Switch Access, Universal Switch and Voice Access give generic feedback and act through gestures.
        val switches = EnabledService(FEEDBACK_GENERIC, CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT or CAPABILITY_CAN_PERFORM_GESTURES)
        assertTrue(zoomControlsNeeded(false, listOf(passwords, switches), false))
        assertTrue(zoomControlsNeeded(false, emptyList(), true))
    }
}
