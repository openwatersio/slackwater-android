package io.openwaters.slackwater.android.data

import io.openwaters.slackwater.database.StationDatabase
import java.io.File

/** [SubordinateCurveParity] on the JVM, over the bundled database in the source tree. */
class SubordinateCurveParityTest : SubordinateCurveParity() {
    override val database: StationDatabase = StationDatabase.open(File("src/main/assets/slackwater/stations.tcdb"))
}
