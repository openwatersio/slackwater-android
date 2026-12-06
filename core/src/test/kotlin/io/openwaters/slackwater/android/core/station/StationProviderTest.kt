package io.openwaters.slackwater.android.core.station

import org.junit.Assert.assertEquals
import org.junit.Test

/** Detail §11: a Nearby card names its station's provider, so two close gauges from different sources read apart. */
class StationProviderTest {
    private fun provider(id: String, kind: StationKind = StationKind.Tide, source: String? = null) =
        StationIdentity(StationId(id), "Station", "", 0.0, 0.0, kind, source = source).provider()

    @Test fun eachBundledSourceIsNamed() {
        assertEquals("NOAA", provider("noaa/9449880"))
        assertEquals("NOAA", provider("current:noaa/PCT1391", StationKind.Current))
        assertEquals("JMA", provider("jma/MZ"))
        assertEquals("TICON-4", provider("ticon/maizuru-hd24-jpn-jodc_jcg"))
        assertEquals("DMI", provider("dmi/20101"))
        assertEquals("LINZ", provider("linz/AUCT"))
        assertEquals("Kartverket", provider("kartverket/OSL"))
        assertEquals("Japan Coast Guard", provider("jhod/0001"))
    }

    @Test fun canadianStationsAreCHS() {
        assertEquals("CHS", provider("chs-07795", StationKind.CanadianTide))
        assertEquals("CHS", provider("chs-current-gate-01", StationKind.CanadianCurrent))
        assertEquals("CHS", provider("chs/07795", StationKind.CanadianTide))
        assertEquals("CHS", provider("chs/07487", StationKind.CanadianCurrent))
        assertEquals("Slackwater", provider("slackwater/1-malibu", StationKind.DerivedGate))
    }

    @Test fun anUnknownPrefixFallsBackToTheCatalogSourceThenThePrefix() {
        assertEquals("Port Authority", provider("other/1", source = "Port Authority"))
        assertEquals("other", provider("other/1"))
        assertEquals("other", provider("other/1", source = " "))
    }
}
