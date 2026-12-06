package io.openwaters.slackwater.android.data

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationResolution
import io.openwaters.slackwater.android.detail.DetailRecords
import io.openwaters.slackwater.android.detail.internalStationLink
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BundledChsMigrationTest {
    @Test
    fun existingDownloadAndLinksReachTheCanonicalBundledStation(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val old = StationId("chs-victoria")
        val canonical = StationId("chs/07120")
        val malibu = StationId("slackwater/1-malibu")
        val catalog = BundledStationCatalog(context.assets)
        val alias = catalog.resolve(old) as StationResolution.Successor
        assertEquals(canonical, alias.id)
        assertEquals(0.0, alias.datumShiftMetres)
        assertEquals(canonical, (catalog.resolve(canonical) as StationResolution.Live).id)
        val links = DetailRecords(context.assets)
        assertEquals(canonical, links.destination(internalStationLink(old))?.first)
        assertEquals(canonical, links.destination(internalStationLink(canonical))?.first)
        assertEquals(malibu, links.destination(internalStationLink(StationId("chs-malibu-rapids")))?.first)
        assertEquals(malibu, links.destination(Uri.parse("https://slackwater.xyz/currents/malibu-rapids"))?.first)

        val directory = File(context.cacheDir, "chs-upgrade-${UUID.randomUUID()}")
        try {
            val legacy = ModelStore(directory)
            legacy.write(old, ModelKind.TIDE, JSONObject().put("offset", 2.5))
            val migrated = ModelStore(directory, legacyIds = catalog::legacyChsModelIds)
            val model = (migrated.read(canonical, ModelKind.TIDE) as StoredModel.Ready).record
            assertEquals(canonical.value, model.getString(ModelStore.STATION_FIELD))
            assertEquals(2.5, model.getDouble("offset"), 0.0)
            assertEquals(setOf(canonical), migrated.storedIds(ModelKind.TIDE))
            migrated.remove(canonical, ModelKind.TIDE)
            assertEquals(StoredModel.Missing, migrated.read(canonical, ModelKind.TIDE))
            assertEquals(StoredModel.Missing, legacy.read(old, ModelKind.TIDE))
        } finally {
            directory.deleteRecursively()
        }
    }
}
