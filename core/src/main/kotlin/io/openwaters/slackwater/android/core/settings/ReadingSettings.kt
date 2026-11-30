package io.openwaters.slackwater.android.core.settings

import io.openwaters.slackwater.android.core.station.StationId

/** The comfort current every surface reads, through the one lookup current-charts §3.1 asks for. */
data class ReadingSettings(val globalKnots: Double = 0.5) {
    init { require(globalKnots.isFinite() && globalKnots in 0.0..10.0) }

    /**
     * Every station reads the global value (#224). A station's own comfort current waits on slackwater-ios#974,
     * and when it comes it is a value stored for that station, never an offset from the global one.
     */
    @Suppress("UNUSED_PARAMETER")
    fun effectiveThresholdKn(id: StationId): Double = globalKnots
}
