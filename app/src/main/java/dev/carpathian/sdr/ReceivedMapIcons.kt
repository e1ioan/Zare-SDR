package dev.carpathian.sdr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.core.graphics.PathParser
import androidx.core.graphics.createBitmap
import dev.carpathian.sdr.core.decoders.ReceivedKind

/** Aircraft noses and vessel bows point up at zero course. Paths use a 32-unit square. */
internal fun entityBitmap(kind: ReceivedKind, density: Float): Bitmap {
    val scale = density.coerceIn(1f, 4f)
    val size = (32 * scale).toInt()
    return createBitmap(size, size).apply {
        this.density = (160 * scale).toInt()
        val canvas = Canvas(this)
        canvas.scale(size / 32f, size / 32f)
        val ink = Color.rgb(12, 29, 40)
        val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
            }
        fun shape(pathData: String, fill: Int) {
            val path = PathParser.createPathFromPathData(pathData)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.8f
            paint.color = ink
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.FILL
            paint.color = fill
            canvas.drawPath(path, paint)
        }
        when (kind) {
            ReceivedKind.AIRCRAFT,
            ReceivedKind.SAR_AIRCRAFT ->
                shape(
                    "M16,1.5 Q18,2 18,8 L18,12 L29.5,19 L29.5,21.5 L18,18 L17.5,24 L22,27 L22,29 L16,27 L10,29 L10,27 L14.5,24 L14,18 L2.5,21.5 L2.5,19 L14,12 L14,8 Q14,2 16,1.5 Z",
                    Color.rgb(218, 161, 255),
                )
            ReceivedKind.VESSEL,
            ReceivedKind.AUXILIARY_CRAFT -> {
                val hull =
                    if (kind == ReceivedKind.VESSEL) Color.rgb(97, 224, 175)
                    else Color.rgb(77, 211, 228)
                shape("M16,1.5 Q23,7 24.5,15 L23,27 Q16,31 9,27 L7.5,15 Q9,7 16,1.5 Z", hull)
                shape("M12,16 L20,16 L20,21 L12,21 Z", Color.WHITE)
                paint.color = ink
                paint.strokeWidth = 1.3f
                canvas.drawLine(16f, 5.5f, 16f, 12f, paint)
                canvas.drawLine(12f, 25f, 20f, 25f, paint)
            }
            ReceivedKind.SONDE -> {
                shape(
                    "M16,2 C28,2 28,14 19,19 L16,21 L13,19 C4,14 4,2 16,2 Z",
                    Color.rgb(255, 206, 92),
                )
                paint.strokeWidth = 2f
                canvas.drawLine(16f, 20f, 16f, 25f, paint)
                shape("M13.5,25 L18.5,25 L18.5,29 L13.5,29 Z", Color.WHITE)
            }
            ReceivedKind.SAFETY_DEVICE -> {
                shape("M16,2 L29,16 L16,30 L3,16 Z", Color.rgb(255, 95, 95))
                paint.color = ink
                paint.strokeWidth = 2.8f
                canvas.drawLine(16f, 10f, 16f, 17f, paint)
                canvas.drawCircle(16f, 22f, 1.5f, paint)
            }
            ReceivedKind.STATION -> {
                shape(
                    "M16,7 L24,28 L20,28 L18.5,24 L13.5,24 L12,28 L8,28 Z",
                    Color.rgb(77, 211, 228),
                )
                shape("M16,3 A4,4 0 1,1 15.99,3 Z", Color.WHITE)
            }
        }
    }
}
