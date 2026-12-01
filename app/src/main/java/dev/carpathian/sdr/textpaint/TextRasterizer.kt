package dev.carpathian.sdr.textpaint

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import dev.carpathian.sdr.core.textpaint.PaintSpec
import dev.carpathian.sdr.core.textpaint.TextBitmap
import kotlin.math.ceil

enum class TextStyle {
    BLOCK,
    SCRIPT,
}

/**
 * Renders text with Android's own fonts at 8x resolution and box-averages down to the preset's row
 * count. Row 0 (top) becomes the highest frequency.
 *
 * BLOCK: bold monospace, height fixed by a reference string so every message has the same letter
 * size, with antialiased edges. SCRIPT: the system "cursive" family (Dancing Script on stock
 * Android; OEMs may substitute), fitted to the text's own height, because cursive needs every
 * available row; strokes slightly thickened so hairlines survive the downsampling.
 */
object TextRasterizer {
    private const val S = 8
    private const val REFERENCE = "Mbdfhklgjpqy"

    fun render(text: String, style: TextStyle, spec: PaintSpec): TextBitmap {
        require(text.isNotBlank() && text.codePointCount(0, text.length) <= 200) {
            "Enter 1–200 visible characters."
        }
        val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                typeface =
                    when (style) {
                        TextStyle.BLOCK -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                        TextStyle.SCRIPT -> Typeface.create("cursive", Typeface.NORMAL)
                    }
                textSize = 100f
                if (style == TextStyle.SCRIPT) {
                    this.style = Paint.Style.FILL_AND_STROKE
                }
            }
        require(
            text.codePoints().allMatch { cp ->
                cp == 32 ||
                    !Character.isISOControl(cp) && paint.hasGlyph(String(Character.toChars(cp)))
            }
        ) {
            "This font cannot draw one or more characters."
        }
        fun bounds(): Rect {
            val ink = Rect()
            paint.getTextBounds(text, 0, text.length, ink)
            require(!ink.isEmpty) { "Text has no visible strokes." }
            if (style == TextStyle.BLOCK) {
                val ref = Rect()
                paint.getTextBounds(REFERENCE, 0, REFERENCE.length, ref)
                ink.top = minOf(ink.top, ref.top)
                ink.bottom = maxOf(ink.bottom, ref.bottom)
            }
            return ink
        }
        paint.textSize *= ((spec.rows - 1) * S - 2f) / bounds().height()
        if (style == TextStyle.SCRIPT) paint.strokeWidth = S * .35f
        val ink = bounds()
        val x = 2 * S - ink.left.toFloat()
        val baseline = (spec.rows * S - ink.height()) / 2f - ink.top
        val columns = ceil((ink.width() + 4.0 * S) / S).toInt()
        require(columns <= TextBitmap.MAX_COLUMNS) { "Shorten the text or choose Block." }
        val pixels = FloatArray(spec.rows * columns)
        // Tile even a 200-character cursive line. Keep raster memory independent of physical width.
        val tileCols = minOf(64, columns)
        val width = tileCols * S
        val height = spec.rows * S
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val argb = IntArray(width * height)
        try {
            val canvas = Canvas(bitmap)
            for (left in 0 until columns step tileCols) {
                bitmap.eraseColor(Color.TRANSPARENT)
                canvas.drawText(text, x - left * S, baseline, paint)
                bitmap.getPixels(argb, 0, width, 0, 0, width, height)
                for (r in 0 until spec.rows) for (c in 0 until minOf(tileCols, columns - left)) {
                    var sum = 0
                    for (dy in 0 until S) for (dx in 0 until S) sum +=
                        argb[(r * S + dy) * width + c * S + dx] ushr 24
                    val v = sum / (255f * S * S)
                    pixels[r * columns + left + c] =
                        if (style == TextStyle.SCRIPT) (v * 1.4f).coerceAtMost(1f) else v
                }
            }
        } finally {
            bitmap.recycle()
        }
        val full = TextBitmap(spec.rows, columns, pixels)
        val first =
            (0 until columns).firstOrNull { !full.columnIsBlank(it) }
                ?: throw IllegalArgumentException("Text has no visible strokes at this size.")
        val last = (columns - 1 downTo first).first { !full.columnIsBlank(it) }
        return full.slice(first, last + 1)
    }
}
