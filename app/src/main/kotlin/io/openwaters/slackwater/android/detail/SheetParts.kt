package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import android.text.format.DateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max

/** The inks the Moon and Sun sheets share, from the iOS palette. */
internal object SheetInk {
    val Foam = Color(0xFFE4F0E4)
    val Leaf = Color(0xFF88B868)
    val Steel = Color(0xFF5888A8)
    val Flood = Color(0xFF4A9FD8)
    val Sun = Color(0xFFF0C860)
    /** iOS `SN.sunrise`: every sun time, whose symbol rather than ink says rise or set. */
    val Sunrise = Color(0xFFF0D890)
    val GraphLine = Color(0xFF38BDF8)
    val Night = Color(0xFF05122A)
}

/** Rows that belong together share one card, so rise and set read as one fact about tonight. */
@Composable
internal fun RowCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = Color.White.copy(alpha = .05f),
        border = BorderStroke(0.5.dp, SheetInk.Leaf.copy(alpha = .16f))) {
        Column(content = content)
    }
}

@Composable
internal fun RowDivider() = HorizontalDivider(Modifier.padding(horizontal = 14.dp), 0.5.dp, SheetInk.Leaf.copy(alpha = .16f))

/** The section-label role: small uppercase monospace, heard in its written case. */
@Composable
internal fun MonoLabel(text: String, color: Color = SheetInk.Foam.copy(alpha = .55f), modifier: Modifier = Modifier) {
    Text(text.uppercase(), modifier.semantics { this.contentDescription = text }, style = MaterialTheme.typography.labelSmall,
        fontFamily = FontFamily.Monospace, color = color)
}

/**
 * Labels for an orbit's two ends, laid out below the drawing rather than over it: each is centred under its end at
 * [centres] (dp from the start edge, one per label in [content]'s order) and kept inside the width, and the row is as
 * tall as the tallest, so large text grows the card instead of clipping.
 */
@Composable
internal fun OrbitEndLabels(centres: List<Float>, content: @Composable () -> Unit) {
    Layout(content = content, modifier = Modifier.fillMaxWidth()) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        layout(constraints.maxWidth, placeables.maxOfOrNull { it.height } ?: 0) {
            placeables.forEachIndexed { index, label ->
                val x = centres[index].dp.roundToPx() - label.width / 2
                label.place(x.coerceIn(0, max(0, constraints.maxWidth - label.width)), 0)
            }
        }
    }
}

/** Month and day, with the year only when it is not the selected instant's, and the local clock. */
internal class SheetDates(locale: Locale, private val zone: ZoneId, selected: Instant) {
    private val year = selected.atZone(zone).year
    private val monthDay = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "MMMd"), locale).withZone(zone)
    private val monthDayYear = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "yMMMd"), locale).withZone(zone)
    private val time = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "jm"), locale).withZone(zone)
    fun day(at: Instant): String = (if (at.atZone(zone).year == year) monthDay else monthDayYear).format(at)
    fun clock(at: Instant): String = time.format(at)
    fun full(at: Instant): String = monthDayYear.format(at)
}
