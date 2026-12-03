package de.fosstenbuch.ui.export

/** Seitengröße in PDF-Punkten (1/72 Zoll) */
data class PageSize(val width: Int, val height: Int)

/**
 * Anordnung der PDF-Seiten untereinander: jede Seite auf die Ansichtsbreite (abzüglich Rand) skaliert,
 * mittig, mit Abstand [gap]. Koordinaten in Pixeln bei Zoom 1 ("Dokument-Pixel"). Reine Logik (testbar).
 */
class PageLayout(sizes: List<PageSize>, val width: Int, margin: Float, gap: Float) {
    val count = sizes.size

    /** Pixel je Punkt bei Zoom 1 */
    val scales = FloatArray(count) { (width - 2 * margin).coerceAtLeast(1f) / sizes[it].width.coerceAtLeast(1) }
    val widths = FloatArray(count) { sizes[it].width * scales[it] }
    val heights = FloatArray(count) { sizes[it].height * scales[it] }
    val lefts = FloatArray(count) { (width - widths[it]) / 2 }
    val tops = FloatArray(count)

    /** Gesamthöhe einschließlich Rand oben und unten */
    val height: Float

    init {
        var y = margin
        for (i in 0 until count) {
            tops[i] = y
            y += heights[i] + gap
        }
        height = if (count == 0) 0f else y - gap + margin
    }

    /** Seiten, die den Bereich [top, bottom] (Dokument-Pixel) berühren; leer, wenn keine */
    fun visible(top: Float, bottom: Float): IntRange {
        var first = -1
        var last = -1
        for (i in 0 until count) {
            if (tops[i] + heights[i] < top) continue
            if (tops[i] > bottom) break
            if (first < 0) first = i
            last = i
        }
        return if (first < 0) IntRange.EMPTY else first..last
    }

    /** Seite in der Mitte des Bereichs [top, bottom] (bzw. die nächstgelegene), für die Seitenanzeige */
    fun pageAt(y: Float): Int {
        if (count == 0) return -1
        for (i in 0 until count) if (y < tops[i] + heights[i]) return i
        return count - 1
    }

    companion object {
        /** Verschiebung auf den gültigen Bereich: [content] = Inhaltsgröße beim aktuellen Zoom, [view] = Ansichtsgröße */
        fun clamp(offset: Float, content: Float, view: Float): Float = offset.coerceIn(0f, (content - view).coerceAtLeast(0f))

        /** Neue Verschiebung, damit der Punkt unter [focus] (Bildschirm-Pixel) beim Zoomwechsel an seinem Platz bleibt */
        fun zoomOffset(offset: Float, focus: Float, oldZoom: Float, newZoom: Float): Float = (offset + focus) / oldZoom * newZoom - focus
    }
}
