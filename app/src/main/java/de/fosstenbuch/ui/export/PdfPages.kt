package de.fosstenbuch.ui.export

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.concurrent.Executors

/**
 * Zeichnet die Seiten einer PDF-Datei mit dem eingebauten [PdfRenderer] (keine Fremdbibliothek).
 * PdfRenderer verträgt keine gleichzeitigen Zugriffe, daher läuft alles auf einem eigenen Thread.
 */
class PdfPages private constructor(private val fd: ParcelFileDescriptor, private val renderer: PdfRenderer, val sizes: List<PageSize>) :
    Closeable {

    /** Ein Ausschnitt für [renderInto]: Seite [index], Abbildung Seitenpunkte → Bitmap-Pixel, Zielbereich in der Bitmap */
    class Part(val index: Int, val matrix: Matrix, val clip: Rect)

    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val white = Paint().apply { color = Color.WHITE }

    /** Nur auf dem Render-Thread gelesen und gesetzt */
    private var closed = false

    /** Ganze Seite [index] in [width] Pixeln Breite; null, wenn bereits geschlossen */
    suspend fun renderPage(index: Int, width: Int): Bitmap? = withContext(dispatcher) {
        if (closed) return@withContext null
        val size = sizes[index]
        val height = (width.toLong() * size.height / size.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE) // Die Seiten haben keinen eigenen Hintergrund
        renderer.openPage(index).use { it.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
        bitmap
    }

    /** Zeichnet die Ausschnitte [parts] in [bitmap] (übriger Bereich durchsichtig); false, wenn bereits geschlossen */
    suspend fun renderInto(bitmap: Bitmap, parts: List<Part>): Boolean = withContext(dispatcher) {
        if (closed) return@withContext false
        bitmap.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(bitmap)
        for (p in parts) {
            canvas.drawRect(p.clip, white)
            renderer.openPage(p.index).use { it.render(bitmap, p.clip, p.matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
        }
        true
    }

    /** Schließt nach dem laufenden Zeichnen; spätere Aufrufe liefern null bzw. false */
    override fun close() {
        dispatcher.executor.execute {
            closed = true
            renderer.close()
            fd.close()
        }
        dispatcher.close() // Bereits eingereihte Aufgaben laufen noch, neue nicht mehr
    }

    companion object {
        /** Öffnet [file] und liest die Seitengrößen. Blockiert; wirft bei fehlender oder beschädigter Datei. */
        fun open(file: File): PdfPages {
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            var renderer: PdfRenderer? = null
            try {
                val r = PdfRenderer(fd).also { renderer = it }
                return PdfPages(fd, r, (0 until r.pageCount).map { i -> r.openPage(i).use { PageSize(it.width, it.height) } })
            } catch (e: Exception) {
                renderer?.close()
                fd.close()
                throw e
            }
        }
    }
}
