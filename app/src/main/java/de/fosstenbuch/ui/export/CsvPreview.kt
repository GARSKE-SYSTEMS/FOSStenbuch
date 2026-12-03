package de.fosstenbuch.ui.export

/**
 * Textansicht einer Export-CSV für die Vorschau: Spalten bündig untereinander (Festbreitenschrift),
 * lange Zellen gekürzt, Zeilenumbrüche in Zellen als "↵". Reine Logik, daher per JUnit testbar.
 */
object CsvPreview {

    /** Längere Zellen werden mit "…" gekürzt, sonst wird die Tabelle sehr breit */
    const val MAX_CELL = 40

    private const val SEPARATOR = " │ "

    /** Liest CSV nach RFC 4180 mit [delimiter]; Anführungszeichen, "" und Zeilenumbrüche in Zellen erlaubt */
    fun parse(text: String, delimiter: Char = ';'): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = if (text.startsWith('﻿')) 1 else 0 // BOM für Excel
        while (i < text.length) {
            val c = text[i]
            when {
                quoted && c == '"' && text.getOrNull(i + 1) == '"' -> { cell.append('"'); i++ }
                c == '"' && (quoted || cell.isEmpty()) -> quoted = !quoted
                quoted -> cell.append(c)
                c == delimiter -> { row += cell.toString(); cell.clear() }
                c == '\r' || c == '\n' -> {
                    if (c == '\r' && text.getOrNull(i + 1) == '\n') i++
                    row += cell.toString(); cell.clear()
                    rows += row; row = mutableListOf()
                }
                else -> cell.append(c)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) rows += row + cell.toString()
        return rows
    }

    /**
     * Zeilen für die Anzeige. Die Spaltenbreiten gelten je Block: Leerzeilen und einzelne Zellen
     * (Überschriften wie "Änderungsprotokoll") trennen Tabellen mit eigenen Spalten.
     */
    fun lines(rows: List<List<String>>): List<String> {
        // Einzelne Zellen ungekürzt: Sie bestimmen keine Spaltenbreite
        val cells = rows.map { r -> if (r.size <= 1) r.map(::oneLine) else r.map { shorten(oneLine(it)) } }
        val out = ArrayList<String>(cells.size)
        var start = 0
        while (start < cells.size) {
            if (cells[start].size <= 1) {
                out += cells[start].firstOrNull().orEmpty()
                start++
                continue
            }
            var end = start
            while (end < cells.size && cells[end].size > 1) end++
            val block = cells.subList(start, end)
            val widths = IntArray(block.maxOf { it.size })
            block.forEach { r -> r.forEachIndexed { j, c -> widths[j] = maxOf(widths[j], c.length) } }
            block.forEach { r ->
                out += r.mapIndexed { j, c -> if (j == r.lastIndex) c else c.padEnd(widths[j]) }.joinToString(SEPARATOR).trimEnd()
            }
            start = end
        }
        return out
    }

    private fun oneLine(cell: String) = cell.replace("\r\n", "\n").replace('\r', '\n').replace("\n", " ↵ ")

    private fun shorten(cell: String) = if (cell.length > MAX_CELL) cell.take(MAX_CELL - 1) + "…" else cell
}
