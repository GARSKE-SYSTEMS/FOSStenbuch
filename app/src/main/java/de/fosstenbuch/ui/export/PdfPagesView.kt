package de.fosstenbuch.ui.export

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import androidx.core.animation.doOnEnd
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Zeigt die Seiten einer PDF-Datei untereinander: Wischen zum Blättern, Zwei-Finger-Zoom, Doppeltipp zum Vergrößern.
 *
 * Zwei Ebenen, damit auch lange Exporte wenig Speicher brauchen: Jede Seite wird einmal in Ansichtsbreite
 * gezeichnet (Zwischenspeicher für einige Seiten). Ist vergrößert, zeichnet [PdfPages] nach dem Wischen bzw. Zoomen
 * zusätzlich den sichtbaren Ausschnitt scharf in Bildschirmgröße darüber.
 */
class PdfPagesView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** Meldet die aktuelle Seite (ab 0) und die Seitenzahl */
    var onPageChanged: ((page: Int, count: Int) -> Unit)? = null

    private var pages: PdfPages? = null
    private var scope: CoroutineScope? = null
    private var layout: PageLayout? = null

    /** Zählt bei jedem neuen Layout hoch; Ergebnisse für ein altes Layout werden verworfen */
    private var generation = 0

    private var zoom = 1f
    private var offX = 0f
    private var offY = 0f
    private var page = -1

    private val density = resources.displayMetrics.density
    private val backgroundColor = MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceContainerHighest)
    private val pagePaint = Paint().apply { color = Color.WHITE }
    private val borderPaint = Paint().apply {
        color = MaterialColors.getColor(this@PdfPagesView, com.google.android.material.R.attr.colorOutlineVariant)
        style = Paint.Style.STROKE
        strokeWidth = density
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val rect = RectF()

    // ── Seitenbilder in Grundauflösung ──
    private val cacheBytes = (Runtime.getRuntime().maxMemory() / 8).coerceAtMost(64L * 1024 * 1024).toInt()
    private val cache = object : LruCache<Int, Bitmap>(cacheBytes) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }
    private val loading = HashSet<Int>()

    // ── Scharfer Ausschnitt beim Vergrößern ──
    private var detail: Bitmap? = null
    private var spare: Bitmap? = null
    private var detailZoom = 1f
    private var detailOffX = 0f
    private var detailOffY = 0f
    private var detailJob: Job? = null
    private val detailRunnable = Runnable { renderDetail() }

    // ── Gesten ──
    private val scroller = OverScroller(context)
    private var zoomAnimator: ValueAnimator? = null
    private var touching = false

    /** In der aktuellen Berührung wurde mit zwei Fingern oder Doppeltipp-Ziehen gezoomt */
    private var scaled = false

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            scaled = true
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomTo(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            scrollTo(offX + distanceX, offY + distanceY)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (scaled) return false // Nach dem Zoomen kein Weiterrollen
            scroller.fling(
                offX.roundToInt(), offY.roundToInt(), -velocityX.roundToInt(), -velocityY.roundToInt(),
                0, maxX().roundToInt(), 0, maxY().roundToInt()
            )
            postInvalidateOnAnimation()
            return true
        }

        // Erst beim Loslassen: Doppeltipp-Ziehen zoomt stufenlos (ScaleGestureDetector) und soll nicht zusätzlich springen
        override fun onDoubleTapEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_UP && !scaled) {
                animateZoom(if (zoom < DOUBLE_TAP_ZOOM * 0.9f) DOUBLE_TAP_ZOOM else 1f, e.x, e.y)
            }
            return true
        }
    })

    /** Zeigt [pages] an; gezeichnet wird in Coroutinen von [scope] (endet mit der Ansicht) */
    fun setDocument(pages: PdfPages, scope: CoroutineScope) {
        this.pages = pages
        this.scope = scope
        zoom = 1f
        offX = 0f
        offY = 0f
        buildLayout()
    }

    /** Gibt die Seitenbilder frei; danach zeigt die Ansicht nichts mehr */
    fun release() {
        removeCallbacks(detailRunnable)
        detailJob?.cancel()
        zoomAnimator?.cancel()
        pages = null
        scope = null
        layout = null
        generation++
        cache.evictAll()
        loading.clear()
        detail = null
        spare = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w != oldw) buildLayout() else clampOffsets()
        if (w != oldw || h != oldh) spare = null
        scheduleDetail()
    }

    /** Ordnet die Seiten für die aktuelle Breite an; die relative Position bleibt erhalten */
    private fun buildLayout() {
        val p = pages ?: return
        if (width == 0) return
        val old = layout
        val fraction = if (old != null && old.height > 0) offY / (old.height * zoom) else 0f
        val l = PageLayout(p.sizes, width, MARGIN_DP * density, GAP_DP * density)
        layout = l
        generation++
        cache.evictAll()
        loading.clear()
        detail = null
        offX = 0f
        offY = fraction * l.height * zoom
        clampOffsets()
        invalidate()
    }

    /**
     * Breite, in der Seite [i] zwischengespeichert wird: höchstens Ansichtsbreite, und so klein,
     * dass mindestens [CACHED_PAGES] Seiten in den Zwischenspeicher passen (sonst würden sich
     * sichtbare Seiten gegenseitig verdrängen und immer neu gezeichnet).
     */
    private fun baseWidth(l: PageLayout, i: Int): Int {
        val maxPixels = cacheBytes / CACHED_PAGES / 4f
        val fit = sqrt(maxPixels * l.widths[i] / l.heights[i])
        return minOf(l.widths[i], fit).roundToInt().coerceAtLeast(1)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(backgroundColor)
        val l = layout ?: return
        val range = l.visible(offY / zoom, (offY + height) / zoom)
        for (i in range) {
            screenRect(l, i, zoom, offX, offY)
            canvas.drawRect(rect, pagePaint)
            val bitmap = cache.get(i)
            if (bitmap != null) canvas.drawBitmap(bitmap, null, rect, bitmapPaint) else request(l, i)
        }
        // Nachbarseiten vorab, damit beim Blättern keine leeren Seiten erscheinen
        if (!range.isEmpty()) {
            if (range.first > 0) request(l, range.first - 1)
            if (range.last < l.count - 1) request(l, range.last + 1)
        }
        detail?.let { d ->
            // Der Ausschnitt gilt für detailZoom/detailOff; bis zum nächsten passend verschoben und skaliert
            val f = zoom / detailZoom
            canvas.save()
            canvas.translate(detailOffX * f - offX, detailOffY * f - offY)
            canvas.scale(f, f)
            canvas.drawBitmap(d, 0f, 0f, bitmapPaint)
            canvas.restore()
        }
        for (i in range) {
            screenRect(l, i, zoom, offX, offY)
            canvas.drawRect(rect, borderPaint)
        }
    }

    /** Setzt [rect] auf Seite [i] in Bildschirm-Pixeln */
    private fun screenRect(l: PageLayout, i: Int, z: Float, ox: Float, oy: Float) {
        rect.set(
            l.lefts[i] * z - ox, l.tops[i] * z - oy,
            (l.lefts[i] + l.widths[i]) * z - ox, (l.tops[i] + l.heights[i]) * z - oy
        )
    }

    /** Zeichnet Seite [i] in Grundauflösung im Hintergrund, falls nicht schon vorhanden oder unterwegs */
    private fun request(l: PageLayout, i: Int) {
        val p = pages ?: return
        val s = scope ?: return
        if (cache.get(i) != null || !loading.add(i)) return
        val gen = generation
        val w = baseWidth(l, i)
        s.launch {
            val bitmap = try {
                p.renderPage(i, w)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch // Bleibt in loading: kein endloses Neuversuchen, die Seite bleibt weiß
            }
            if (gen != generation) return@launch
            loading.remove(i)
            if (bitmap != null) {
                cache.put(i, bitmap)
                invalidate()
            }
        }
    }

    // ── Scharfer Ausschnitt ──

    private fun scheduleDetail() {
        removeCallbacks(detailRunnable)
        postDelayed(detailRunnable, DETAIL_DELAY_MS)
    }

    private fun renderDetail() {
        val l = layout ?: return
        val p = pages ?: return
        val s = scope ?: return
        if (width == 0 || height == 0) return
        // Erst wenn alles ruht: Während Gesten und Animationen genügt die Grundauflösung
        if (touching || !scroller.isFinished || zoomAnimator?.isRunning == true) {
            scheduleDetail()
            return
        }
        val range = l.visible(offY / zoom, (offY + height) / zoom)
        if (range.none { l.widths[it] * zoom > baseWidth(l, it) * 1.1f }) {
            // Grundauflösung reicht (nicht vergrößert)
            detailJob?.cancel()
            if (detail != null) {
                detail = null
                invalidate()
            }
            return
        }
        if (detail != null && detailZoom == zoom && detailOffX == offX && detailOffY == offY) return
        val z = zoom
        val ox = offX
        val oy = offY
        val parts = range.mapNotNull { i ->
            screenRect(l, i, z, ox, oy)
            val clip = Rect(
                floor(rect.left).toInt().coerceAtLeast(0), floor(rect.top).toInt().coerceAtLeast(0),
                ceil(rect.right).toInt().coerceAtMost(width), ceil(rect.bottom).toInt().coerceAtMost(height)
            )
            if (clip.isEmpty) return@mapNotNull null
            val scale = l.scales[i] * z
            PdfPages.Part(i, Matrix().apply { setScale(scale, scale); postTranslate(rect.left, rect.top) }, clip)
        }
        // Der Puffer wird nie angezeigt, solange in ihn gezeichnet wird (siehe Tausch unten)
        val target = spare?.takeIf { it.width == width && it.height == height }
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { spare = it }
        val gen = generation
        detailJob?.cancel()
        detailJob = s.launch {
            val done = try {
                p.renderInto(target, parts)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (!done || gen != generation) return@launch
            spare = detail
            detail = target
            detailZoom = z
            detailOffX = ox
            detailOffY = oy
            invalidate()
        }
    }

    // ── Bewegen und Zoomen ──

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (layout == null) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            scroller.forceFinished(true)
            zoomAnimator?.cancel()
            scaled = false
            touching = true
        }
        scaleDetector.onTouchEvent(event)
        gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            touching = false
            scheduleDetail()
        }
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            offX = scroller.currX.toFloat()
            offY = scroller.currY.toFloat()
            clampOffsets()
            postInvalidateOnAnimation()
        }
    }

    private fun scrollTo(x: Float, y: Float) {
        offX = x
        offY = y
        clampOffsets()
        invalidate()
    }

    private fun zoomTo(z: Float, focusX: Float, focusY: Float) {
        val newZoom = z.coerceIn(1f, MAX_ZOOM)
        offX = PageLayout.zoomOffset(offX, focusX, zoom, newZoom)
        offY = PageLayout.zoomOffset(offY, focusY, zoom, newZoom)
        zoom = newZoom
        clampOffsets()
        invalidate()
    }

    private fun animateZoom(target: Float, focusX: Float, focusY: Float) {
        zoomAnimator?.cancel()
        zoomAnimator = ValueAnimator.ofFloat(zoom, target).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { zoomTo(it.animatedValue as Float, focusX, focusY) }
            doOnEnd { scheduleDetail() }
            start()
        }
    }

    private fun maxX() = ((layout?.width ?: 0) * zoom - width).coerceAtLeast(0f)
    private fun maxY() = ((layout?.height ?: 0f) * zoom - height).coerceAtLeast(0f)

    /** Hält die Verschiebung im gültigen Bereich und meldet die aktuelle Seite */
    private fun clampOffsets() {
        val l = layout ?: return
        offX = PageLayout.clamp(offX, l.width * zoom, width.toFloat())
        offY = PageLayout.clamp(offY, l.height * zoom, height.toFloat())
        awakenScrollBars()
        scheduleDetail()
        // Oben die erste, unten die letzte Seite; dazwischen anteilig durch den sichtbaren Bereich
        val max = maxY()
        val y = (offY + if (max > 0) height * offY / max else 0f) / zoom
        val current = l.pageAt(y)
        if (current != page) {
            page = current
            // Nicht direkt: computeScroll läuft während des Zeichnens, Textänderungen dort lösen ein neues Layout aus
            post { onPageChanged?.invoke(current, l.count) }
        }
    }

    // Bildlaufleisten (android:scrollbars im Layout)
    override fun computeVerticalScrollRange() = ((layout?.height ?: 0f) * zoom).roundToInt()
    override fun computeVerticalScrollOffset() = offY.roundToInt()
    override fun computeVerticalScrollExtent() = height
    override fun computeHorizontalScrollRange() = ((layout?.width ?: 0) * zoom).roundToInt()
    override fun computeHorizontalScrollOffset() = offX.roundToInt()
    override fun computeHorizontalScrollExtent() = width

    private companion object {
        const val MAX_ZOOM = 5f
        const val DOUBLE_TAP_ZOOM = 2.5f
        const val MARGIN_DP = 8f
        const val GAP_DP = 8f
        const val CACHED_PAGES = 8
        const val DETAIL_DELAY_MS = 150L
    }
}
