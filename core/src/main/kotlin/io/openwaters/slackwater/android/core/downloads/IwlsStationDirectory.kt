package io.openwaters.slackwater.android.core.downloads

import com.google.gson.JsonParser
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.iwls.IwlsAttemptLock
import io.openwaters.slackwater.iwls.IwlsClient
import io.openwaters.slackwater.iwls.IwlsException
import io.openwaters.slackwater.iwls.IwlsFetch
import io.openwaters.slackwater.iwls.IwlsStation
import io.openwaters.slackwater.iwls.IwlsTransport
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CancellationException

internal class IwlsStationDirectory(
    cacheDirectory: File,
    private val transport: IwlsTransport,
    private val attemptLock: IwlsAttemptLock? = null,
) {
    private val stationsFile = File(cacheDirectory, "IwlsStations.json")

    suspend fun resolve(station: StationIdentity, series: String, now: Instant): IwlsStation {
        val code = station.id.value.takeIf { it.startsWith("chs/") }?.removePrefix("chs/")
        fun resolve(body: String, list: List<IwlsStation>): IwlsStation {
            if (code == null) return IwlsFetch.resolve(station.name, station.latitude, station.longitude, series, list)
            // The shared decoder retains the API handle but discards the public station code.
            val rows = JsonParser.parseString(body).asJsonArray
            return list.filterIndexed { index, candidate ->
                val publicCode = rows[index].asJsonObject.get("code")
                publicCode?.isJsonPrimitive == true && publicCode.asJsonPrimitive.isString &&
                    publicCode.asString == code && series in candidate.timeSeries
            }.singleOrNull() ?: throw IwlsException.Permanent("No unique IWLS station for code $code and series $series")
        }
        val cached = try {
            if (stationsFile.isFile) stationsFile.readText().let { resolve(it, IwlsFetch.decodeStations(it)) } else null
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IwlsException.Permanent) {
            // IWLS may have added or moved a station since this list was written.
            null
        }
        val age = Duration.between(Instant.ofEpochMilli(stationsFile.lastModified()), now)
        if (cached != null && !age.isNegative && age < Duration.ofDays(7)) return cached
        var body: String? = null
        val stations = try {
            val recordingTransport = IwlsTransport { url -> transport.get(url).also { body = it.body } }
            IwlsClient(recordingTransport, attemptLock).stationList()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: IwlsException) {
            return cached ?: throw failed
        }
        // Save only a decoded response. Concurrent readers always see a complete list.
        try {
            stationsFile.parentFile.mkdirs()
            val temp = File.createTempFile("IwlsStations", ".tmp", stationsFile.parentFile)
            try {
                temp.writeText(requireNotNull(body))
                temp.setLastModified(now.toEpochMilli())
                Files.move(temp.toPath(), stationsFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temp.delete()
            }
        } catch (_: IOException) {
            // The fetched list still resolves this station when cache storage is unavailable.
        }
        return resolve(requireNotNull(body), stations)
    }
}
