package io.openwaters.slackwater.android.core.station

import java.time.ZoneId
import java.time.ZoneOffset

@JvmInline
value class StationId(val value: String)

enum class StationKind { Tide, Current, CanadianTide, DerivedGate, CanadianCurrent, Retired, Restricted }

data class StationIdentity(
    val id: StationId,
    val name: String,
    val region: String,
    val latitude: Double,
    val longitude: Double,
    val kind: StationKind,
    val aliases: List<String> = emptyList(),
    val timezone: String? = null,
    val source: String? = null,
    val license: String? = null,
    val legacyId: StationId? = null,
    val chsObservationsAvailable: Boolean = false,
)

private val providerNames = mapOf(
    "noaa" to "NOAA", "ticon" to "TICON-4", "jma" to "JMA", "dmi" to "DMI",
    "linz" to "LINZ", "kartverket" to "Kartverket", "jhod" to "Japan Coast Guard",
    "chs" to "CHS", "slackwater" to "Slackwater",
)

/** Whose data the station is, as Nearby cards print it: "NOAA", "JMA", "CHS". Proper names, never translated. */
fun StationIdentity.provider(): String {
    if (id.value.startsWith("chs-")) return "CHS"
    val prefix = id.value.removePrefix("current:").substringBefore('/')
    return providerNames[prefix] ?: source?.takeIf(String::isNotBlank) ?: prefix
}

fun StationIdentity.currentGateZone(): ZoneId =
    timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneOffset.UTC

data class StationPlace(val series: StationSeries, val name: String)

enum class StationSeries { Tide, Current }

val StationIdentity.series: StationSeries?
    get() = when (kind) {
        StationKind.Tide, StationKind.CanadianTide -> StationSeries.Tide
        StationKind.Current, StationKind.DerivedGate, StationKind.CanadianCurrent -> StationSeries.Current
        StationKind.Retired, StationKind.Restricted -> null
    }

/** Namesake groups use the display name and series. Persist the station ID across renames. */
val StationIdentity.place: StationPlace?
    get() = series?.let { StationPlace(it, java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFC)) }
