package io.openwaters.slackwater.android.alerts

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import io.openwaters.slackwater.android.core.planning.*
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.data.HeightUnits
import java.time.Instant
import java.util.Locale
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The editor in a German activity, where the alert dialog's own window reads German too. */
class AlertEditorLocaleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val station = StationIdentity(StationId("a"), "Hope Bay", "", 0.0, 0.0, StationKind.Tide)
    private val date = Instant.now().plusSeconds(86400)
    private lateinit var previous: Configuration

    @Suppress("DEPRECATION")
    private fun useConfiguration(configuration: Configuration) = compose.runOnUiThread {
        compose.activity.resources.updateConfiguration(configuration, compose.activity.resources.displayMetrics)
    }

    @Before fun speakGerman() {
        previous = Configuration(compose.activity.resources.configuration)
        useConfiguration(Configuration(previous).apply { setLocale(Locale.GERMANY) })
    }

    // The activity's resources can share their configuration with the app's, so later tests get it back.
    @After fun restoreLanguage() = useConfiguration(previous)

    @Test fun aGermanReaderTypesAHeightWithADecimalComma() {
        var saved: AlertRule? = null
        val falling = AlertTrigger.TideCrossing(2.56, false)
        compose.setContent {
            AlertEditor(AlertEditorDraft(AlertRule.forEditor(station.id, falling, date), station, date), true, HeightUnits.METRIC,
                onSave = { saved = it }, onDelete = {}, onPremium = {}, onDismiss = {})
        }
        compose.onNodeWithText("Hope Bay · fällt unter 2,56 m").assertExists()
        compose.onNode(hasSetTextAction()).assertTextContains("2,56")
        compose.onNode(hasSetTextAction()).performTextReplacement("2,5")
        compose.onNodeWithText("Hope Bay · fällt unter 2,50 m").assertExists()
        compose.onNodeWithText("Sichern").performClick()
        compose.runOnIdle { assertEquals(2.5, (requireNotNull(saved).trigger as AlertTrigger.TideCrossing).heightM, 0.0) }
    }

    @Test fun aGermanReaderCanStillTypeADot() {
        var saved: AlertRule? = null
        compose.setContent {
            AlertEditor(AlertEditorDraft(AlertRule.forEditor(station.id, AlertTrigger.TideCrossing(2.56, true), date), station, date),
                true, HeightUnits.IMPERIAL, onSave = { saved = it }, onDelete = {}, onPremium = {}, onDismiss = {})
        }
        compose.onNode(hasSetTextAction()).performTextReplacement("10.5")
        compose.onNodeWithText("Hope Bay · steigt über 10,5 ft").assertExists()
        compose.onNodeWithText("Sichern").performClick()
        compose.runOnIdle { assertEquals(3.2004, (requireNotNull(saved).trigger as AlertTrigger.TideCrossing).heightM, 1e-9) }
    }
}
