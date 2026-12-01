package dev.carpathian.sdr

import android.graphics.*
import androidx.core.graphics.createBitmap
import kotlin.math.roundToInt

/** Local sprites are also available with the empty/offline style. Artwork is in dp. */
private fun mapSprite(density: Float, draw: Canvas.(Paint) -> Unit): Bitmap {
    val px = (32 * density).roundToInt().coerceAtLeast(1)
    return createBitmap(px, px).apply {
        this.density = (160 * density).roundToInt()
        Canvas(this).apply {
            scale(px / 32f, px / 32f)
            draw(Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND })
        }
    }
}

internal fun satelliteMapIcon(density: Float, accent: Int) =
    mapSprite(density) { p ->
        rotate(-32f, 16f, 16f)
        p.color = Color.WHITE
        drawRoundRect(1f, 10f, 10f, 22f, 1f, 1f, p)
        drawRoundRect(22f, 10f, 31f, 22f, 1f, 1f, p)
        drawRect(8f, 14.5f, 24f, 17.5f, p)
        drawRoundRect(11f, 9f, 21f, 23f, 2f, 2f, p)
        p.color = 0xff173144.toInt()
        for (x in listOf(2.5f, 23.5f)) {
            drawRect(x, 11.5f, x + 6f, 20.5f, p)
        }
        p.color = accent
        drawRoundRect(12.5f, 10.5f, 19.5f, 21.5f, 1f, 1f, p)
        p.strokeWidth = 1f
        for (x in listOf(2.5f, 23.5f)) {
            drawLine(x + 3f, 11.5f, x + 3f, 20.5f, p)
            drawLine(x, 16f, x + 6f, 16f, p)
        }
    }

internal fun phoneMapIcon(density: Float, directed: Boolean) =
    mapSprite(density) { p ->
        if (directed) {
            val tip =
                Path().apply {
                    moveTo(16f, 1.5f)
                    lineTo(22f, 11f)
                    lineTo(10f, 11f)
                    close()
                }
            p.color = Color.WHITE
            p.style = Paint.Style.FILL_AND_STROKE
            p.strokeWidth = 2f
            drawPath(tip, p)
            p.color = 0xff166bd0.toInt()
            p.style = Paint.Style.FILL
            drawPath(tip, p)
        }
        p.color = Color.WHITE
        drawCircle(16f, 16f, 7f, p)
        p.color = 0xff166bd0.toInt()
        drawCircle(16f, 16f, 5.2f, p)
    }
