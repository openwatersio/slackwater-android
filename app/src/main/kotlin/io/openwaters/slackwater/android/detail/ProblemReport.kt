package io.openwaters.slackwater.android.detail

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.net.Uri
import android.text.format.DateFormat
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.core.content.pm.PackageInfoCompat
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.station.StationIdentity
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal const val SUPPORT_EMAIL = "slackwater@openwaters.io"

/** What a report is about (detail §§10.2, 13). Picking it is the whole form; the note is whatever they type in mail. */
internal enum class ReportKind(val subject: Int) {
    LOCATION(R.string.detail_wrong_place),
    METADATA(R.string.detail_wrong_name),
    HEIGHT(R.string.detail_wrong_prediction),
    /** The unavailable page's "Share station details", which asks for a contact or a licence instead of a reading. */
    UNAVAILABLE(R.string.detail_report_unavailable);

    val prompt: Int get() = if (this == UNAVAILABLE) R.string.detail_report_prompt_unavailable else R.string.detail_report_prompt

    /** A station with no predictions has no moment, and printing one invites a look at a curve that does not exist. */
    val carriesMoment: Boolean get() = this != UNAVAILABLE

    companion object {
        val menu = listOf(LOCATION, METADATA, HEIGHT)
    }
}

/** The same "version (build)" pair the About dialog shows, so a report and a screenshot of it name the same build. */
internal fun appVersionLabel(context: Context): String {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    return "${info.versionName} (${PackageInfoCompat.getLongVersionCode(info)})"
}

/**
 * The localized date and clock with the year and zone that a mail opened weeks later somewhere else still needs.
 * The clock follows the device's 12/24-hour setting, as the chart's does, so the report reads like the screen.
 */
internal fun reportMoment(resources: Resources, moment: Instant, zone: ZoneId, clock24: Boolean): String {
    val locale = resources.configuration.locales[0]
    val at = moment.atZone(zone)
    return resources.getString(R.string.detail_report_moment_value,
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale).format(at),
        DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, if (clock24) "Hm" else "hm"), locale).format(at),
        DateTimeFormatter.ofPattern("zzz", locale).format(at))
}

/**
 * The prompt, a blank gap for the reporter's note, then "— details —" and the lines a reader needs to reopen what
 * the reporter saw. [moment] is the selected time; with none, the report carries [now], the time it is sent.
 */
internal fun reportBody(resources: Resources, kind: ReportKind, station: StationIdentity, moment: Instant?,
                        link: String?, version: String, zone: ZoneId, clock24: Boolean, now: Instant = Instant.now()): String =
    listOfNotNull(
        resources.getString(kind.prompt), "", "",
        resources.getString(R.string.detail_report_details),
        resources.getString(R.string.detail_report_station, station.name, station.id.value),
        if (kind.carriesMoment) resources.getString(R.string.detail_report_moment, reportMoment(resources, moment ?: now, zone, clock24)) else null,
        link?.let { resources.getString(R.string.detail_report_link, it) },
        resources.getString(R.string.detail_report_app, version),
    ).joinToString("\n")

internal fun reportMailUri(subject: String, body: String): Uri =
    Uri.parse("mailto:$SUPPORT_EMAIL?subject=" + Uri.encode(subject) + "&body=" + Uri.encode(body))

/** Opens a report's mailto; false when no app takes it. Tests provide one that keeps the report it was given. */
internal fun interface ReportMailer {
    fun open(context: Context, mail: Uri): Boolean
}

internal val LocalReportMailer = staticCompositionLocalOf {
    ReportMailer { context, mail ->
        try { context.startActivity(Intent(Intent.ACTION_SENDTO, mail)); true } catch (_: ActivityNotFoundException) { false }
    }
}

/** Without a mail app the subject leads the copied text, since nothing else will carry it into the paste. */
internal fun reportClipboard(subject: String, body: String): String = subject + "\n\n" + body
