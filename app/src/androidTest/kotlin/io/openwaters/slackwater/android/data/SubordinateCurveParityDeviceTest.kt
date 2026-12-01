package io.openwaters.slackwater.android.data

import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.database.StationDatabase

/**
 * [SubordinateCurveParity] on the device, over the database packaged in the app: the prepared curve and the engine's
 * point reading agree as the device computes them, where the app runs. Each point reading takes milliseconds here, so
 * it checks fewer moments at each station than the JVM run, which covers every turn.
 */
class SubordinateCurveParityDeviceTest : SubordinateCurveParity() {
    override val database: StationDatabase =
        InstrumentationRegistry.getInstrumentation().targetContext.assets.openStationDatabase("stations.tcdb")
    override val randomMoments = 6
    override val turnsChecked = 2
}
