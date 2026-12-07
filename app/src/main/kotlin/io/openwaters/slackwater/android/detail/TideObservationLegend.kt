package io.openwaters.slackwater.android.detail

import android.text.format.DateFormat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.alerts.plotZone
import io.openwaters.slackwater.android.core.downloads.ObservationGauge
import io.openwaters.slackwater.android.core.downloads.ObservedTide
import io.openwaters.slackwater.android.core.downloads.TideObservations
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.formatHeightValue
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.delay

@Composable
internal fun rememberTideObservations(gauge: ObservationGauge?): ObservedTide? {
    if (gauge == null) return null
    return key(gauge) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val observed by produceState<ObservedTide?>(null, lifecycle) {
            val source = TideObservations()
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    val to = Instant.now().truncatedTo(ChronoUnit.MINUTES)
                    value = source.read(gauge, to.minus(1, ChronoUnit.DAYS), to)
                    delay(5 * 60_000L)
                }
            }
        }
        observed
    }
}

@Composable
internal fun TideObservationLegend(station: StationIdentity, observed: ObservedTide, imperial: Boolean) {
    val latest = observed.points.last()
    val locale = LocalConfiguration.current.locales[0]
    val clock = if (DateFormat.is24HourFormat(LocalContext.current)) "Hm" else "hm"
    val formatter = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "MMMd${clock}z"), locale)
    val time = formatter.withZone(station.plotZone()).format(latest.time)
    val unit = stringResource(if (imperial) R.string.unit_feet else R.string.unit_metres)
    val height = stringResource(R.string.card_value_unit, formatHeightValue(latest.heightMetres, imperial, locale), unit)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(8.dp)) { drawCircle(Color(ObservationInk)) }
        Text(stringResource(R.string.detail_latest_observation, height, time), style = MaterialTheme.typography.labelLarge)
    }
    for (line in observed.attribution.ifEmpty { listOf(stringResource(R.string.detail_chs_observations_credit)) }) {
        Text(line, style = MaterialTheme.typography.bodySmall)
    }
}
