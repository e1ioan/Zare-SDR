package dev.carpathian.sdr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import androidx.core.graphics.createBitmap
import dev.carpathian.sdr.core.FrequencyProjection
import dev.carpathian.sdr.core.FrequencyViewport
import dev.carpathian.sdr.core.PlotRegion
import dev.carpathian.sdr.core.ProjectedWaterfall
import dev.carpathian.sdr.core.RfInterval
import dev.carpathian.sdr.core.SignalPeakFrame
import dev.carpathian.sdr.core.WaterfallHistory
import dev.carpathian.sdr.core.WaterfallPalette
import dev.carpathian.sdr.core.WaterfallSpan

/** Main-thread renderer: one reusable bitmap and pixel array, fixed memory. */
class WaterfallView(context: Context) : View(context) {
    private var bitmap: Bitmap? = null
    private var pixels = IntArray(0)
    private var rowSpans = arrayOfNulls<WaterfallSpan>(0)
    private var version = -1L
    private var floor = Float.NaN
    private var range = Float.NaN
    private var palette = WaterfallPalette.ORIGINAL
    private var gapColor = WaterfallPalette.ORIGINAL.emptyColor
    private var monochrome = false
    private var waterfallFraction = ReceiverPlotScale.DEFAULT_WATERFALL
    private var bandwidth = 0
    private var side = 0
    private var sampleRate = 1_024_000
    private var rfCenterHz = 0L
    private val filter = Paint().apply { color = 0x12e7b35b }
    private var history: WaterfallHistory? = null
    private val paint = Paint().apply { isFilterBitmap = false }
    private val center =
        Paint().apply {
            color = 0xffdbb36b.toInt()
            strokeWidth = resources.displayMetrics.density
        }
    private val bounds = Rect()
    private val destination = RectF()
    private var viewport = FrequencyViewport()
    private var projection: FrequencyProjection? = null
    private var projected: ProjectedWaterfall? = null
    private var channel = 0.5f
    private var listeningHz: Long? = null
    private var targeting = false
    private var locked = false
    private var pendingClick = false
    private var tapFraction = 0.5f
    private var tapRow = 0.5f

    init {
        isClickable = true
        contentDescription =
            "Frequency waterfall; tap focus to inspect, tap compressed side or double tap to tune, drag to tune, pinch to zoom"
    }

    var onTune: (Float) -> Unit = {}
    var onTransform: (Float, Float) -> Unit = { _, _ -> }
    private var inspection: android.graphics.PointF? = null
    private var inspectionHz: Double? = null
    private var inspectionRevision = 0
    var onGestureStart: () -> Unit = {}
    var onInspect: (Float, Float) -> Unit = { _, _ -> }
    internal var focusActions: FocusGraphActions? = null
    internal var onInspectAbsolute: (Double, Float) -> Unit = { _, _ -> }

    private fun markInspection(x: Float, y: Float, hz: Double? = null) {
        inspection = android.graphics.PointF(x, y)
        inspectionHz = hz
        val revision = ++inspectionRevision
        invalidate()
        postDelayed(
            {
                if (revision == inspectionRevision) {
                    inspection = null
                    inspectionHz = null
                    invalidate()
                }
            },
            2000,
        )
    }

    private val gestures =
        GraphGestures(
            context,
            { locked },
            { width },
            { onGestureStart() },
            { x, y ->
                markInspection(x, y)
                tapFraction = x / width
                tapRow = y / height
                performClick()
            },
            { fraction -> onTune(fraction) },
            { zoom, pan -> onTransform(zoom, pan) },
            focus = { event ->
                focusActions
                    ?.takeUnless { targeting }
                    ?.let { actions ->
                        // Retain the rows displayed at pointer-down, not those arriving while the
                        // single tap waits for double-tap confirmation.
                        val h = history
                        val row =
                            h?.rowAt(
                                ReceiverPlotScale.historyY(
                                    event.y / height.coerceAtLeast(1),
                                    waterfallFraction,
                                    h.rows,
                                )
                            )
                        actions.copy(
                            inspect = { hz, x, y ->
                                markInspection(x, y, hz)
                                onInspectAbsolute(hz, row?.levelAt(hz) ?: Float.NaN)
                            },
                            signalSnap =
                                actions.signalSnap?.let { snap ->
                                    // Use the row actually drawn under the finger. Never substitute
                                    // a current spectrum or rows arriving during confirmation.
                                    val drawn =
                                        if (h != null && destination.height() > 0f)
                                            projected?.takeIf { it.width == width }?.renderedRowAt(
                                                h,
                                                actions.projection,
                                                event.y / destination.height(),
                                            )
                                        else null
                                    snap.copy(frame = drawn?.let { SignalPeakFrame(it) })
                                },
                        )
                    }
            },
        )

    override fun performClick(): Boolean {
        super.performClick()
        if (!locked)
            onInspect(
                tapFraction,
                ReceiverPlotScale.historyY(
                    tapRow,
                    waterfallFraction,
                    history?.rows ?: ReceiverPlotScale.DEFAULT_VISIBLE_ROWS,
                ),
            )
        return true
    }

    // GraphGestures confirms single taps asynchronously and calls performClick above.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(
            event.actionMasked != MotionEvent.ACTION_UP &&
                event.actionMasked != MotionEvent.ACTION_CANCEL
        )
        return gestures.touch(event)
    }

    fun update(
        value: WaterfallHistory,
        floorDb: Float,
        frameVersion: Long,
        view: FrequencyViewport,
        channelPosition: Float,
        tuningLocked: Boolean,
        rangeDb: Float,
        filterWidth: Int,
        filterSide: Int,
        rate: Int,
        palette: WaterfallPalette = WaterfallPalette.ORIGINAL,
        monochrome: Boolean = false,
        waterfallFraction: Float = ReceiverPlotScale.DEFAULT_WATERFALL,
        targeting: Boolean = false,
        centerHz: Long = 0,
        listeningHz: Long? = null,
        projection: FrequencyProjection? = null,
    ) {
        if (this.projection !== projection) {
            if ((this.projection == null) != (projection == null)) {
                projected = null
                bitmap = null
                pixels = IntArray(0)
                rowSpans = arrayOfNulls(0)
                version = -1
            }
            this.projection = projection
            invalidate()
        }
        if (this.targeting != targeting) {
            this.targeting = targeting
            invalidate()
        }
        if (this.waterfallFraction != waterfallFraction) {
            this.waterfallFraction = waterfallFraction
            invalidate()
        }
        val styleChanged = this.palette != palette || this.monochrome != monochrome
        this.palette = palette
        this.monochrome = monochrome
        gapColor = if (monochrome) 0xff000000.toInt() else palette.emptyColor
        if (styleChanged) invalidate()
        if (bandwidth != filterWidth || side != filterSide || sampleRate != rate) {
            bandwidth = filterWidth
            side = filterSide
            sampleRate = rate
            invalidate()
        }
        if (viewport != view || channel != channelPosition) {
            viewport = view
            channel = channelPosition
            invalidate()
        }
        if (rfCenterHz != centerHz) {
            rfCenterHz = centerHz
            invalidate()
        }
        if (this.listeningHz != listeningHz) {
            this.listeningHz = listeningHz
            invalidate()
        }
        locked = tuningLocked
        if (projection != null) {
            if (
                history !== value ||
                    version != frameVersion ||
                    floorDb != floor ||
                    rangeDb != range ||
                    styleChanged
            )
                invalidate()
            history = value
            floor = floorDb
            range = rangeDb
            version = frameVersion
            return
        }
        if (history !== value || bitmap?.width != value.width || bitmap?.height != value.rows) {
            bitmap?.recycle()
            bitmap = createBitmap(value.width, value.rows)
            pixels = IntArray(value.width * value.rows)
            rowSpans = arrayOfNulls(value.rows)
            version = -1
            history = value
        }
        if (styleChanged || version != frameVersion || floorDb != floor || rangeDb != range) {
            version = value.pixels(floorDb, pixels, rangeDb, palette, gapColor, rowSpans)
            floor = floorDb
            range = rangeDb
            bitmap!!.setPixels(pixels, 0, value.width, 0, 0, value.width, value.rows)
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val saved = canvas.save()
        try {
            canvas.clipRect(0, 0, width, height)

            canvas.drawColor(gapColor)
            val p = projection
            if (p != null && width > 0 && height > 0) {
                history?.let { h ->
                    if (projected?.width != width || bitmap?.height != h.rows) {
                        bitmap = createBitmap(width, h.rows)
                        projected = ProjectedWaterfall(h.rows, width)
                    }
                    val cache = requireNotNull(projected)
                    val image = requireNotNull(bitmap)
                    if (cache.render(h, p, floor, range, palette, gapColor))
                        image.setPixels(cache.renderedPixels(), 0, width, 0, 0, width, h.rows)
                    bounds.set(0, 0, image.width, image.height)
                    destination.set(
                        0f,
                        0f,
                        width.toFloat(),
                        ReceiverPlotScale.bitmapHeight(
                            height.toFloat(),
                            waterfallFraction,
                            image.height,
                        ),
                    )
                    canvas.drawBitmap(image, bounds, destination, paint)
                }
                if (p.hasFlanks) {
                    val strength = ((p.zoom - 1) / .3).coerceIn(0.0, 1.0)
                    filter.color = ((12 * strength).toInt() shl 24) or 0xffffff
                    p.segments
                        .filter { it.region != PlotRegion.FOCUS }
                        .forEach { flank ->
                            canvas.drawRect(
                                (flank.left * width).toFloat(),
                                0f,
                                (flank.right * width).toFloat(),
                                height.toFloat(),
                                filter,
                            )
                        }
                    center.color = ((85 * strength).toInt() shl 24) or 0xffffff
                    p.flankSeams.forEach { segment ->
                        val at = (segment.right * width).toFloat()
                        canvas.drawLine(at, 0f, at, height.toFloat(), center)
                    }
                }
            } else
                bitmap?.let {
                    val current = WaterfallSpan(rfCenterHz, sampleRate)
                    val pitch =
                        ReceiverPlotScale.bitmapHeight(
                            height.toFloat(),
                            waterfallFraction,
                            it.height,
                        ) / it.height
                    // Contiguous rows with the same RF span share a draw call. Retunes preserve the
                    // overlapping history; frequencies outside the original capture remain blank.
                    var first = 0
                    while (first < rowSpans.size && first * pitch < height) {
                        val span = rowSpans[first]
                        var end = first + 1
                        while (end < rowSpans.size && rowSpans[end] == span) end++
                        if (span != null) {
                            val left = width * span.leftIn(viewport, current)
                            val right = left + width * span.widthIn(viewport, current)
                            if (right > 0 && left < width) {
                                bounds.set(0, first, it.width, end)
                                destination.set(
                                    left.toFloat(),
                                    first * pitch,
                                    right.toFloat(),
                                    end * pitch,
                                )
                                canvas.drawBitmap(it, bounds, destination, paint)
                            }
                        }
                        first = end
                    }
                }
            if (targeting) return
            filter.color = if (monochrome) 0x22ffffff else 0x12e7b35b
            center.color = if (monochrome) 0xffeeeeee.toInt() else 0xffdbb36b.toInt()
            if (p != null) {
                val tuned =
                    listeningHz?.toDouble() ?: (rfCenterHz + (channel.toDouble() - .5) * sampleRate)
                val half = bandwidth / 2.0
                val middle = tuned + side * half
                RfInterval(middle - half, middle + half).intersect(p.visible)?.let { interval ->
                    canvas.drawRect(
                        p.pixelAt(interval.lowHz, width.toDouble())!!.toFloat(),
                        0f,
                        p.pixelAt(interval.highHz, width.toDouble())!!.toFloat(),
                        height.toFloat(),
                        filter,
                    )
                }
                p.pixelAt(tuned, width.toDouble())?.let {
                    canvas.drawLine(it.toFloat(), 0f, it.toFloat(), height.toFloat(), center)
                }
            } else {
                val channelX = width / 2f
                val half = width * bandwidth / 2f / sampleRate * viewport.zoom
                val middle = channelX + side * half
                canvas.drawRect(middle - half, 0f, middle + half, height.toFloat(), filter)
                canvas.drawLine(channelX, 0f, channelX, height.toFloat(), center)
            }
            inspection?.let { point ->
                val x =
                    inspectionHz?.let { p?.pixelAt(it, width.toDouble())?.toFloat() }
                        ?: point.x.takeIf { inspectionHz == null }
                x?.let { canvas.drawLine(it, 0f, it, height.toFloat(), center) }
                canvas.drawLine(0f, point.y, width.toFloat(), point.y, center)
            }
        } finally {
            canvas.restoreToCount(saved)
        }
    }
}
