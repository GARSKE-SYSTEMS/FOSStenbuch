package de.fosstenbuch.ui.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportPreviewLogicTest {

    // ── CSV ──

    @Test
    fun `parse handles BOM, quotes, escaped quotes, line breaks and CRLF`() {
        val text = "﻿a;\"b;c\";\"sagte \"\"hallo\"\"\"\r\n\"Zeile 1\nZeile 2\";x\r\n\r\nletzte"
        val rows = CsvPreview.parse(text)
        assertEquals(
            listOf(
                listOf("a", "b;c", "sagte \"hallo\""),
                listOf("Zeile 1\nZeile 2", "x"),
                listOf(""),
                listOf("letzte")
            ),
            rows
        )
    }

    @Test
    fun `parse keeps empty cells and ignores final line break`() {
        assertEquals(listOf(listOf("a", "", ""), listOf("", "b")), CsvPreview.parse("a;;\r\n;b\r\n"))
    }

    @Test
    fun `lines aligns columns per block and leaves single cells alone`() {
        val rows = listOf(
            listOf("Datenexport – kein Fahrtenbuch zur Vorlage"),
            listOf(""),
            listOf("ID", "Zweck"),
            listOf("12345", "Privat"),
            listOf(""),
            listOf("Änderungsprotokoll"),
            listOf("Zeit", "Feld"),
            listOf("1", "Ziel")
        )
        assertEquals(
            listOf(
                "Datenexport – kein Fahrtenbuch zur Vorlage",
                "",
                "ID    │ Zweck",
                "12345 │ Privat",
                "",
                "Änderungsprotokoll",
                "Zeit │ Feld",
                "1    │ Ziel"
            ),
            CsvPreview.lines(rows)
        )
    }

    @Test
    fun `lines shortens long cells and shows line breaks`() {
        val long = "x".repeat(CsvPreview.MAX_CELL + 10)
        val lines = CsvPreview.lines(listOf(listOf(long, "a\r\nb")))
        val first = lines.single().substringBefore(" │ ")
        assertEquals(CsvPreview.MAX_CELL, first.length)
        assertTrue(first.endsWith("…"))
        assertTrue(lines.single().endsWith("a ↵ b"))
    }

    // ── Seitenlayout ──

    private val a4Landscape = PageSize(842, 595)

    @Test
    fun `pages are scaled to view width minus margins and stacked with gaps`() {
        val l = PageLayout(listOf(a4Landscape, a4Landscape), width = 1000, margin = 10f, gap = 20f)
        assertEquals(980f / 842, l.scales[0], 1e-4f)
        assertEquals(980f, l.widths[0], 1e-3f)
        assertEquals(10f, l.lefts[0], 1e-3f)
        assertEquals(10f, l.tops[0], 1e-3f)
        assertEquals(10f + l.heights[0] + 20f, l.tops[1], 1e-3f)
        assertEquals(l.tops[1] + l.heights[1] + 10f, l.height, 1e-3f)
    }

    @Test
    fun `visible returns the pages touching the range`() {
        val l = PageLayout(List(5) { a4Landscape }, width = 852, margin = 5f, gap = 10f) // Seitenhöhe 595
        assertEquals(0..0, l.visible(0f, 100f))
        assertEquals(0..1, l.visible(500f, 700f))
        assertEquals(4..4, l.visible(l.height - 10f, l.height))
        assertTrue(l.visible(l.height + 100f, l.height + 200f).isEmpty())
        assertTrue(PageLayout(emptyList(), 100, 0f, 0f).visible(0f, 100f).isEmpty())
    }

    @Test
    fun `pageAt returns the page at or after the position`() {
        val l = PageLayout(List(3) { a4Landscape }, width = 852, margin = 5f, gap = 10f)
        assertEquals(0, l.pageAt(0f))
        assertEquals(1, l.pageAt(l.tops[1] + 1f))
        assertEquals(2, l.pageAt(l.height + 50f))
        assertEquals(-1, PageLayout(emptyList(), 100, 0f, 0f).pageAt(0f))
    }

    @Test
    fun `clamp keeps the offset inside the content`() {
        assertEquals(0f, PageLayout.clamp(-50f, 2000f, 1000f), 0f)
        assertEquals(1000f, PageLayout.clamp(1500f, 2000f, 1000f), 0f)
        assertEquals(300f, PageLayout.clamp(300f, 2000f, 1000f), 0f)
        assertEquals(0f, PageLayout.clamp(300f, 500f, 1000f), 0f) // Inhalt kleiner als Ansicht
    }

    @Test
    fun `zoomOffset keeps the point under the focus in place`() {
        val offset = 200f
        val focus = 300f
        val newOffset = PageLayout.zoomOffset(offset, focus, oldZoom = 1f, newZoom = 2f)
        // Dokumentpunkt unter dem Fokus vorher und nachher gleich
        assertEquals((offset + focus) / 1f, (newOffset + focus) / 2f, 1e-3f)
    }
}
