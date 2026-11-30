package io.openwaters.slackwater.android.sharing

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.core.planning.*
import io.openwaters.slackwater.android.core.prediction.TimeSpan
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.data.ReadingPreferences
import io.openwaters.slackwater.android.data.SetFormat
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class PrintableTableDocumentTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val document = PrintableTableDocument(context)
    private val zone = ZoneId.of("America/Vancouver")
    private val first = LocalDate.of(2025, 11, 1)
    private val station = StationIdentity(StationId("fixture/current"), "Boundary Pass", "Gulf Islands",
        48.7, -123.0, StationKind.Current, timezone = zone.id)

    private fun table(
        span: PrintSpan, busy: Boolean = false, station: StationIdentity = this.station,
        count: Int = if (span == PrintSpan.MONTH) 30 else 7,
    ): PrintableTable {
        val tide = station.series == StationSeries.Tide
        val pattern = when {
            tide -> listOf(PrintEventKind.HIGH, PrintEventKind.LOW)
            station.kind == StationKind.DerivedGate -> listOf(PrintEventKind.SLACK)
            else -> listOf(PrintEventKind.SLACK, PrintEventKind.MAX_FLOOD, PrintEventKind.SLACK, PrintEventKind.MAX_EBB)
        }
        val days = List(count) { index ->
            val date = first.plusDays(index.toLong())
            val start = date.atStartOfDay(zone).toInstant()
            val entries = List(if (busy) 75 else if (tide) 4 else 8) { n ->
                val kind = pattern[n % pattern.size]
                val max = kind == PrintEventKind.MAX_FLOOD || kind == PrintEventKind.MAX_EBB
                PrintEntry(start.plusSeconds(n * if (busy) 1100L else if (tide) 21600L else 10800L), kind,
                    heightM = if (tide) 3.1 else null, speedKnots = if (max) 2.4 else null,
                    setDegrees = if (max) 110.0 else null, night = n < 2)
            }
            PrintDay(date, start.plusSeconds(27000), start.plusSeconds(60000), entries)
        }
        val range = TimeSpan(first.atStartOfDay(zone).toInstant(), first.plusDays(count.toLong()).atStartOfDay(zone).toInstant())
        return PrintableTable(station, span, range, zone, listOf(range), days, 110.0, 290.0,
            "NOAA PUG1600", null, "https://slackwater.xyz/current/boundary-pass", range.start)
    }

    private fun inspect(bytes: ByteArray, name: String, check: (PdfRenderer) -> Unit) {
        val export = InstrumentationRegistry.getArguments().getString("retainPrintSamples") == "true"
        val file = File(context.cacheDir, name)
        file.writeBytes(bytes)
        try { PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use(check) }
        finally { if (!export) file.delete() }
    }

    private fun raster(page: PdfRenderer.Page): Bitmap {
        val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
        return bitmap
    }

    @Test fun usualCurrentMonthFitsOneLetterSheetAndNightMarksStayWithinMargins() {
        val sample = table(PrintSpan.MONTH)
        val bytes = document.render(sample, ReadingPreferences(), Locale.US)
        inspect(bytes, "current-month-letter.pdf") { pdf ->
            assertEquals(1, pdf.pageCount)
            pdf.openPage(0).use { page ->
                assertEquals(612, page.width)
                assertEquals(792, page.height)
                val image = raster(page)
                var nightPixels = 0
                for (y in 0 until image.height) for (x in 0 until image.width) {
                    val pixel = image.getPixel(x, y)
                    if (x < 36 || y < 36 || x >= image.width - 36 || y >= image.height - 36) {
                        if (pixel != Color.WHITE) fail("Ink in margin at ($x,$y)")
                    }
                    if (pixel == 0xffe8ecf2.toInt()) nightPixels++
                }
                assertTrue("Night event markers should be visible", nightPixels > 200)
                image.recycle()
            }
        }
        val fmt = PrintTableFormat(context, sample, ReadingPreferences(), Locale.US)
        assertTrue(fmt.facts().contains("PDT/PST"))
        assertTrue(PrintableTableDocument.isLetter(Locale.forLanguageTag("fr-CA-u-ms-ussystem")))
        assertFalse(PrintableTableDocument.isLetter(Locale.forLanguageTag("en-US-u-ms-metric")))
    }

    @Test fun weekHeaderIdentifiesThePredictionYearAndBothSidesOfNewYear() {
        val sample = table(PrintSpan.WEEK)
        fun header(start: LocalDate): String {
            val range = TimeSpan(start.atStartOfDay(zone).toInstant(), start.plusDays(7).atStartOfDay(zone).toInstant())
            return PrintTableFormat(context, sample.copy(range = range), ReadingPreferences(), Locale.US).title()
        }
        val january = header(LocalDate.of(2027, 1, 1))
        assertTrue(january, listOf("Jan", "1", "7", "2027").all { it in january })
        val newYear = header(LocalDate.of(2026, 12, 29))
        assertTrue(newYear, listOf("Dec", "29", "2026", "Jan", "4", "2027").all { it in newYear })
    }

    @Test fun monthPrintsBlockSpecificSetsAndRoundsSmallNegativeSpeedsToPositiveZero() {
        val sample = table(PrintSpan.MONTH).copy(floodDegrees = null, ebbDegrees = 270.0)
        val prefs = ReadingPreferences(setFormat = SetFormat.DEGREES)
        val fmt = PrintTableFormat(context, sample, prefs, Locale.US)
        val flood = PrintEntry(sample.range.start, PrintEventKind.MAX_FLOOD, speedKnots = 2.1, setDegrees = 355.0)
        assertTrue(fmt.monthToken(flood).endsWith("2.1 355°"))
        assertTrue(fmt.monthToken(flood.copy(setDegrees = 350.0)).endsWith("2.1 350°"))
        assertFalse("°" in fmt.monthToken(flood.copy(kind = PrintEventKind.MAX_EBB, setDegrees = 270.0)))
        assertTrue("270°" in fmt.facts())
        for (speed in listOf(-0.0, -0.001)) assertEquals("0.0", fmt.weekCells(flood.copy(speedKnots = speed))[2])
    }

    // Current charts at slackwater-ios e8e3c13 (PR #973) names the column "Direction"; neither iOS's English "Set" nor the moonset "Set" may reach it.
    @Test fun weekCurrentTableNamesItsDirectionColumnDirectionInEveryLocale() {
        val sample = table(PrintSpan.WEEK)
        for ((tag, heading) in listOf("en-US" to "Direction", "da" to "Retning", "de" to "Richtung", "es-ES" to "Dirección",
            "fi" to "Suunta", "fr-CA" to "Direction", "ga" to "Treo", "gd" to "Comhair", "it" to "Direzione", "ja" to "方向",
            "ko" to "방향", "nb" to "Retning", "nl" to "Richting", "pt-BR" to "Direção", "pt-PT" to "Direção", "sv" to "Riktning")) {
            val locale = Locale.forLanguageTag(tag)
            assertEquals("$locale", heading, PrintTableFormat(context, sample, ReadingPreferences(), locale).headings().last())
        }
    }

    @Test fun chsStationsPrintTheClauseTenNoticeOnEveryWeekAndMonthPage() {
        val english = listOf(
            "This product is not to be used for navigation.",
            "This product was made by or for the User and contains intellectual property (Data) of the Canadian " +
                "Hydrographic Service of the Department of Fisheries and Oceans.",
            "The copyrights in the Data are and remain the property of His Majesty the King in Right of Canada and " +
                "shall not be sold, licensed, leased, assigned or given to a third party.",
            "The incorporation of the Data in this product does not constitute an endorsement or an approval of this " +
                "product by the Canadian Hydrographic Service, the Department of Fisheries and Oceans or His Majesty " +
                "the King in Right of Canada.",
        )
        // CHS's own French text of clause 10, from www.marees.gc.ca/fr/accord-de-licence (modified 2023-08-14).
        val french = listOf(
            "Ce produit ne doit pas être utilisé pour la navigation.",
            "Ce produit a été conçu par ou pour l'Utilisateur à partir de données dont la propriété intellectuelle " +
                "appartient au Service hydrographique du Canada (ministère des Pêches et des Océans).",
            "Les droits d'auteur sur les données sont et demeurent la propriété de Sa Majesté le Roi du chef du Canada " +
                "et ne doivent pas être vendus, concédés sous licence, loués, cédés ou donnés à un tiers.",
            "L'incorporation de ces données dans ce produit ne constitue aucunement une approbation du produit par le " +
                "Service hydrographique du Canada, le ministère des Pêches et des Océans ou Sa Majesté le Roi du chef " +
                "du Canada.",
        )
        fun pdfText(page: PdfRenderer.Page) = Api35PdfText.read(page).replace(Regex("\\s+"), " ")
        fun assertNotice(label: String, pdf: PdfRenderer, clauses: List<String>) {
            if (Build.VERSION.SDK_INT < 35) return
            for (n in 0 until pdf.pageCount) pdf.openPage(n).use { page ->
                val text = pdfText(page)
                for (clause in clauses) assertTrue("$label page $n: $clause", clause in text)
                // One language per sheet: the French notice replaces the English rather than joining it.
                val otherFirst = if (clauses === french) english.first() else french.first()
                assertFalse("$label page $n carries both notices", otherFirst in text)
            }
        }
        for (kind in listOf(StationKind.CanadianCurrent, StationKind.CanadianTide, StationKind.DerivedGate)) {
            val chs = station.copy(id = StationId("chs-fixture"), kind = kind)
            for (span in PrintSpan.entries) {
                // The source labels production prints: a derived gate names its reference port.
                val source = if (kind == StationKind.DerivedGate) "Point Atkinson" else "CHS"
                // A 31-day month, the longest table, so the one-sheet check below covers every month.
                val sample = table(span, station = chs, count = if (span == PrintSpan.MONTH) 31 else 7).copy(source = source, datum = "LLWLT".takeIf { kind == StationKind.CanadianTide })
                // A French PDF prints CHS's French text; every other language prints the English. The app's only
                // French is French (Canada), which Android also picks for French from elsewhere.
                for (locale in listOf(Locale.US, Locale.GERMANY, Locale.JAPAN)) assertEquals("$kind $span $locale",
                    english.joinToString(" "), PrintTableFormat(context, sample, ReadingPreferences(), locale).licenceNotice())
                for (locale in listOf(Locale.CANADA_FRENCH, Locale.FRANCE)) assertEquals("$kind $span $locale",
                    french.joinToString(" "), PrintTableFormat(context, sample, ReadingPreferences(), locale).licenceNotice())
                for ((locale, clauses) in listOf(Locale.US to english, Locale.CANADA_FRENCH to french)) {
                    inspect(document.render(sample, ReadingPreferences(), locale), "chs-$kind-$span-$locale.pdf") { pdf ->
                        // A usual month still fits one sheet with the notice in its footer, the longer French too.
                        if (span == PrintSpan.MONTH) assertEquals("$kind $locale", 1, pdf.pageCount)
                        assertNotice("$kind $span $locale", pdf, clauses)
                    }
                }
            }
        }
        val busy = table(PrintSpan.MONTH, busy = true, station = station.copy(kind = StationKind.CanadianCurrent)).copy(source = "CHS")
        inspect(document.render(busy, ReadingPreferences(), Locale.CANADA_FRENCH), "chs-busy.pdf") { pdf ->
            assertTrue(pdf.pageCount > 1)
            assertNotice("busy", pdf, french)
        }
        // A page extracted for printing carries the notice too.
        inspect(document.render(busy, ReadingPreferences(), Locale.CANADA_FRENCH, pages = setOf(1)), "chs-selected.pdf") { pdf ->
            assertEquals(1, pdf.pageCount)
            assertNotice("selected", pdf, french)
        }
        val other = table(PrintSpan.MONTH)
        assertNull(PrintTableFormat(context, other, ReadingPreferences(), Locale.US).licenceNotice())
        inspect(document.render(other, ReadingPreferences(), Locale.US), "noaa-month.pdf") { pdf ->
            if (Build.VERSION.SDK_INT >= 35) pdf.openPage(0).use { page ->
                assertFalse("Hydrographic" in pdfText(page))
            }
        }
    }

    @Test fun translatedDenseTablesRepeatHeadersAndSelectedPagesMatchThePreview() {
        val locale = Locale.CANADA_FRENCH
        val original = table(PrintSpan.MONTH, busy = true)
        val sample = original.copy(station = station.copy(name =
            "Passage maritime entre les îles et le chenal septentrional du détroit de Géorgie"),
            covered = listOf(TimeSpan(original.range.start.plusSeconds(86400), original.range.end.minusSeconds(86400))),
            attribution = "Service hydrographique du Canada. ".repeat(12))
        val bytes = document.render(sample, ReadingPreferences(), locale)
        assertTrue(document.coverageNote(sample, locale)!!.startsWith("Les prévisions"))
        val selected = document.render(sample, ReadingPreferences(), locale, pages = setOf(1))
        inspect(bytes, "courants-mensuels-a4.pdf") { full ->
            assertTrue(full.pageCount > 1)
            for (n in 0 until full.pageCount) full.openPage(n).use { page ->
                assertEquals(595, page.width)
                assertEquals(842, page.height)
                if (Build.VERSION.SDK_INT >= 35) {
                    val text = Api35PdfText.read(page)
                    assertTrue(text.contains("Flot maximal"))
                    assertTrue(text.contains("Imprimé"))
                    assertTrue(text.contains("navigation"))
                    assertTrue(text.contains("Passage maritime"))
                }
            }
            full.openPage(1).use { originalPage ->
                inspect(selected, "courants-selection.pdf") { extract ->
                    assertEquals(1, extract.pageCount)
                    extract.openPage(0).use { page ->
                        val a = raster(originalPage)
                        val b = raster(page)
                        assertTrue(a.sameAs(b))
                        a.recycle()
                        b.recycle()
                    }
                }
            }
        }
    }
}

// JUnit reflects on every test method on API 26. Keep API 35 types out of that class.
@androidx.annotation.RequiresApi(35)
private object Api35PdfText {
    fun read(page: PdfRenderer.Page): String =
        page.textContents.joinToString(" ") { it.text }
}
