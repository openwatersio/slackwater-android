package io.openwaters.slackwater.android.detail

import io.openwaters.slackwater.android.StationDialogContent
import io.openwaters.slackwater.android.rememberStationDialog
import io.openwaters.slackwater.android.sharing.*
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.*
import java.time.format.TextStyle
import java.time.format.DateTimeFormatter
import java.time.LocalDate
import java.time.Duration
import io.openwaters.slackwater.android.core.timeline.TimelineMode
import io.openwaters.slackwater.android.core.timeline.TimelineAction

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.openwaters.slackwater.android.BuildConfig
import io.openwaters.slackwater.android.map.PremiumSheet
import io.openwaters.slackwater.android.map.SPARKLE
import io.openwaters.slackwater.android.calendars.StationCalendarButton
import io.openwaters.slackwater.android.calendars.StationCalendarsDialog
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.alerts.ReminderAccessStore
import io.openwaters.slackwater.android.alerts.activeAt
import io.openwaters.slackwater.android.core.planning.*
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.data.ReadingPreferences
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SchedulePanel(
    station: StationIdentity, moment: Instant, repository: PredictionRepository,
    preferences: ReadingPreferences, modelRevision: Long,
    timeline: DetailTimeline? = null, onChooseDate: (() -> Unit)? = null,
    endAction: (@Composable RowScope.() -> Unit)? = null,
) {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val source = remember(repository) { StationTableSource(context.applicationContext.assets, repository) }
    val zone = remember(station.timezone) { station.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneOffset.UTC }
    var offset by rememberSaveable(station.id.value) { mutableIntStateOf(0) }
    val today = moment.atZone(zone).toLocalDate()
    val preview = timeline?.mode == TimelineMode.PREVIEW
    val start = if (preview) today else timeline?.state?.anchor ?: today.plusWeeks(offset.toLong())
    val anchor = start.atStartOfDay(zone).toInstant()
    var failed by remember(station.id, anchor, modelRevision) { mutableStateOf(false) }
    val week by key(station.id, anchor, modelRevision) {
        produceState<PrintableTable?>(null) {
            try { value = source.load(station, PrintSpan.WEEK, anchor, Instant.now()) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
        }
    }
    if (failed) {
        Text(stringResource(R.string.schedule_unavailable))
        if (offset != 0) TextButton(onClick = { offset = 0 }) { Text(stringResource(R.string.schedule_reset)) }
    }
    val data = week ?: return
    if (data.unavailableReason != null && data.unavailableReason != PredictionResult.Reason.OUTSIDE_COVERAGE &&
        offset == 0) return
    var expanded by rememberSaveable(station.id.value, start.toEpochDay()) { mutableStateOf<Long?>(start.toEpochDay()) }
    val scope = rememberCoroutineScope()
    var sheet by rememberStationDialog(false, station.id.value)
    var support by rememberStationDialog(false)
    val format = remember(data, preferences, locale) {
        PrintTableFormat(context, data, preferences, locale)
    }
    val selected = timeline?.state?.selected ?: moment
    val days = remember(data, preview) {
        if (!preview) data.days else data.days.map { day ->
            day.copy(entries = day.entries.filter { it.kind == PrintEventKind.HIGH || it.kind == PrintEventKind.LOW })
        }
    }
    val rows = remember(days) { days.flatMap { it.entries } }
    val nearest = rows.minByOrNull { Duration.between(it.time, selected).abs() }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.schedule_title), style = MaterialTheme.typography.titleLarge)
        val end = if (preview) data.covered.lastOrNull()?.end?.minusNanos(1)?.atZone(zone)?.toLocalDate() ?: start
            else start.plusDays(6)
        ScheduleWeekBar(start, end, moment, zone, onChooseDate.takeUnless { preview },
            if (preview) null else { change ->
                if (timeline == null) offset += change else timeline.dispatch(TimelineAction.PickDay(start.plusWeeks(change.toLong())))
            })
        format.coverage()?.let { Text(it) }
        if (data.unavailableReason != null) Text(stringResource(R.string.schedule_unavailable))
        else for (day in days.filter { it.entries.isNotEmpty() }) {
            val key = day.date.toEpochDay()
            val label = when (day.date) {
                today -> stringResource(R.string.panel_today)
                today.plusDays(1) -> stringResource(R.string.panel_tomorrow)
                today.minusDays(1) -> stringResource(R.string.panel_yesterday)
                else -> null
            }
            val isOpen = expanded == key
            val disclosure = stringResource(if (isOpen) R.string.panel_expanded else R.string.panel_collapsed)
            // The locale's abbreviated month and day, written by ICU as the week bar writes its range ("Dec. 6" in
            // English (Canada)), with the year only outside this one. The calendar is Gregorian throughout, matching
            // the date the row stands for and the year it is compared by, whatever calendar the locale prefers.
            val dayDate = remember(locale, day.date, today.year) {
                val skeleton = if (day.date.year == today.year) "MMMd" else "yMMMd"
                val gregorian = android.icu.util.ULocale.forLocale(locale).setKeywordValue("calendar", "gregorian")
                android.icu.text.DateFormat.getInstanceForSkeleton(skeleton, gregorian).apply {
                    timeZone = android.icu.util.TimeZone.GMT_ZONE
                    (calendar as? android.icu.util.GregorianCalendar)?.gregorianChange = java.util.Date(Long.MIN_VALUE)
                }.format(java.util.Date(day.date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()))
            }
            Row(Modifier.fillMaxWidth().testTag("schedule-day-${day.date}").clickable {
                expanded = if (isOpen) null else key
            }.semantics { stateDescription = disclosure }.heightIn(min = 48.dp).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(label ?: day.date.dayOfWeek.getDisplayName(TextStyle.SHORT, locale), style = MaterialTheme.typography.titleSmall)
                    Text(dayDate, style = MaterialTheme.typography.bodySmall)
                }
                if (!isOpen) {
                    Column(horizontalAlignment = Alignment.End) {
                        val rise = day.sunrise?.let(format::time) ?: "—"
                        val set = day.sunset?.let(format::time) ?: "—"
                        val sunInk = MaterialTheme.colorScheme.tertiary
                        val riseLabel = stringResource(R.string.panel_at, stringResource(R.string.panel_rise), rise)
                        val setLabel = stringResource(R.string.panel_at, stringResource(R.string.panel_set), set)
                        Text("☀↑ $rise", Modifier.clearAndSetSemantics { contentDescription = riseLabel }, color = sunInk, style = MaterialTheme.typography.labelSmall)
                        Text("☀↓ $set", Modifier.clearAndSetSemantics { contentDescription = setLabel }, color = sunInk, style = MaterialTheme.typography.labelSmall)
                    }
                }
                Text(if (isOpen) "⌄" else "›", Modifier.padding(horizontal = 6.dp).clearAndSetSemantics { })
            }
            if (expanded == key) {
                for (entry in day.entries) {
                    val active = entry == nearest
                    ScheduleEventRow(entry, format, active, timeline?.let { { it.jump(entry.time) } })
                }
            }
        }
        HorizontalDivider()
        // The table's last line: Print Table at the start, marked as Premium, and the caller's action at the end.
        Row(Modifier.fillMaxWidth().testTag("schedule-actions"), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            val print = stringResource(R.string.detail_print_table)
            val spoken = "$print, ${stringResource(R.string.settings_premium)}"
            TextButton(onClick = {
                scope.launch {
                    val allowed = try {
                        ReminderAccessStore.get(context).current().activeAt(Instant.now())
                    } catch (_: java.io.IOException) {
                        false
                    }
                    if (allowed) sheet = true else support = true
                }
            }, modifier = Modifier.weight(1f, fill = false).testTag("printable-tables-row").semantics { contentDescription = spoken }) {
                Text(SPARKLE, Modifier.padding(end = 6.dp).clearAndSetSemantics { })
                Text(print)
            }
            endAction?.invoke(this)
        }
    }
    if (support && BuildConfig.PREMIUM_ENABLED) StationDialogContent { PremiumSheet { support = false } }
    else if (support) AlertDialog(onDismissRequest = { support = false },
        title = { Text(stringResource(R.string.schedule_support_title)) },
        text = { Text(stringResource(R.string.schedule_premium_message)) },
        confirmButton = { TextButton(onClick = { support = false }) { Text(stringResource(R.string.close)) } })
    if (sheet) StationDialogContent {
        key(anchor, modelRevision, preferences) {
            PrintableTableSheet(station.name, load = { period ->
                source.load(station, period, anchor, Instant.now())
            }, onDismiss = { sheet = false })
        }
    }
}

@Composable
internal fun DetailSchedule(
    station: StationIdentity, timeline: DetailTimeline, preferences: ReadingPreferences,
    repository: PredictionRepository, modelRevision: Long, onChooseDate: () -> Unit,
) {
    // The panel drops its contents while a week reloads, which any saved model's change starts, so the calendars
    // dialog lives out here. It still closes if the page loses its predictions.
    var calendars by rememberStationDialog(false)
    SchedulePanel(station, timeline.state.now, repository, preferences, modelRevision, timeline, onChooseDate,
        endAction = { StationCalendarButton(Modifier.weight(1f, fill = false)) { calendars = true } })
    if (calendars) StationCalendarsDialog(station.id) { calendars = false }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScheduleWeekBar(start: LocalDate, end: LocalDate, moment: Instant, zone: ZoneId,
                             choose: (() -> Unit)?, change: ((Int) -> Unit)?) {
    val locale = LocalConfiguration.current.locales[0]
    val year = moment.atZone(zone).year
    val skeleton = if (start.year == year && end.year == year) "MMMd" else "yMMMd"
    val range = remember(start, end, locale, zone, skeleton) {
        android.icu.text.DateIntervalFormat.getInstance(skeleton, locale).apply {
            timeZone = android.icu.util.TimeZone.getTimeZone(zone.id)
        }.format(android.icu.util.DateInterval(start.atStartOfDay(zone).toInstant().toEpochMilli(),
            end.atStartOfDay(zone).toInstant().toEpochMilli()))
    }
    val label = @Composable {
        if (choose == null) Text(range, textAlign = TextAlign.Center)
        else TextButton(onClick = choose, modifier = Modifier.testTag("schedule-week")) { Text("▦  $range  ›", textAlign = TextAlign.Center) }
    }
    // A preview's range stands alone at the start, as the title above it does.
    if (change == null) return label()
    // One row: previous week at the start edge, the range (the date picker when it opens one) centred, next week at
    // the end edge. The arrows mirror in right-to-left layouts, as Material's date picker does.
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { change(-1) }) {
            Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.schedule_earlier))
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { label() }
        IconButton(onClick = { change(1) }) {
            Icon(painterResource(R.drawable.ic_arrow_forward), stringResource(R.string.schedule_later))
        }
    }
}

@Composable
internal fun DetailDatePicker(initial: LocalDate, onPick: (LocalDate) -> Unit, onDismiss: () -> Unit) {
    val state = rememberDatePickerState(initialSelectedDateMillis = initial.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        yearRange = 1..9999)
    DatePickerDialog(onDismissRequest = onDismiss,
        confirmButton = { TextButton(enabled = state.selectedDateMillis != null, onClick = {
            state.selectedDateMillis?.let { onPick(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) }
        }) { Text(stringResource(R.string.panel_show)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } }) {
        DatePicker(state, title = { Text(stringResource(R.string.panel_choose_date), Modifier.padding(16.dp)) })
    }
}

@Composable
private fun ScheduleEventRow(entry: PrintEntry, format: PrintTableFormat, active: Boolean, jump: (() -> Unit)?) {
    val green = Color(0xFF88B868)
    val ink = Color(0xFF142333)
    val cells = format.weekCells(entry)
    val (glyph, fill) = when (entry.kind) {
        PrintEventKind.HIGH -> "↑" to Color(0xFF2DD4BF)
        PrintEventKind.LOW -> "↓" to Color(0xFFFBBF24)
        PrintEventKind.MAX_FLOOD, PrintEventKind.MIN_FLOOD -> (if (entry.setDegrees == null) "•" else "↑") to Color(0xFF4A9FD8)
        PrintEventKind.MAX_EBB, PrintEventKind.MIN_EBB -> (if (entry.setDegrees == null) "•" else "↑") to Color(0xFFE8A33D)
        PrintEventKind.SLACK -> "≈" to Color(0xFFB6C6CE)
        PrintEventKind.SOLAR_ECLIPSE -> "☀" to Color(0xFF6B2A18)
        PrintEventKind.LUNAR_ECLIPSE -> "🌘" to Color(0xFF6B2A18)
    }
    val eclipse = entry.peak != null
    Row(Modifier.fillMaxWidth().testTag("schedule-event-${entry.time}").heightIn(min = 48.dp)
        .background(if (active) green.copy(alpha = .13f) else Color.Transparent)
        .selectable(active, enabled = jump != null) { jump?.invoke() },
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Box(Modifier.width(2.dp).height(40.dp).background(if (active) green else Color.Transparent))
        // Tabular figures line the digits up down the column in the body font, which keeps the locale's "a.m." at its
        // natural spacing where monospace would give each period and space a full digit's width.
        Text(cells.first(), Modifier.widthIn(min = 65.dp).padding(start = 4.dp),
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
        val value = entry.peak?.let(format::time) ?: format.scheduleValue(entry) ?: "—"
        Text(value, Modifier.weight(1f).padding(horizontal = 4.dp), textAlign = androidx.compose.ui.text.style.TextAlign.End)
        val bearing = cells.getOrNull(3)?.takeUnless { it == "—" }
        val kind = when (entry.kind) {
            PrintEventKind.MAX_FLOOD -> stringResource(R.string.panel_flood)
            PrintEventKind.MAX_EBB -> stringResource(R.string.panel_ebb)
            PrintEventKind.LUNAR_ECLIPSE -> stringResource(R.string.schedule_eclipse)
            else -> format.name(entry.kind)
        }
        val label = listOfNotNull(bearing, kind).joinToString(" ").uppercase(LocalConfiguration.current.locales[0])
        // The pill wraps its arrow and label and sits at the row's end. Its slot is at least 120 dp wide, so the values
        // beside it stay in one column for any pill up to that width; a longer label widens its own row's slot.
        Box(Modifier.widthIn(min = 120.dp), contentAlignment = Alignment.CenterEnd) {
            Surface(color = fill, contentColor = if (eclipse) Color.White else ink, shape = MaterialTheme.shapes.small,
                modifier = Modifier.testTag("schedule-pill")) {
                Row(Modifier.widthIn(max = 148.dp).padding(horizontal = 6.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(glyph, Modifier.rotate(entry.setDegrees?.toFloat() ?: 0f).clearAndSetSemantics { })
                    Text(label, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
