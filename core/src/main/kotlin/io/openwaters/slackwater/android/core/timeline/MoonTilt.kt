package io.openwaters.slackwater.android.core.timeline

import io.openwaters.almanac.Observer
import io.openwaters.almanac.moonOrientation
import java.time.Instant

/**
 * The clockwise screen rotation, in degrees, that turns a Moon lit from the right so its bright limb points the way
 * the real Moon's does from [observer] at [at] (scrubber §14). Almanac's bright limb less the parallactic angle is the
 * limb's angle from the zenith, counterclockwise as the observer faces the Moon. Screen y runs down and rotation turns
 * clockwise, so straight up is −90° and that angle subtracts. Throws outside Almanac's supported years.
 */
fun moonTiltDegrees(at: Instant, observer: Observer): Double {
    val orientation = moonOrientation(at, observer)
    return -90 - (orientation.brightLimbAngleDeg - orientation.parallacticAngleDeg)
}
