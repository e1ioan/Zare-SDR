package dev.carpathian.sdr

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.carpathian.sdr.core.foxhunt.BeamResult
import dev.carpathian.sdr.core.foxhunt.SweepSnapshot
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

@Immutable
internal data class FoxPalette(
    val background: Color,
    val text: Color,
    val muted: Color,
    val lit: Color,
    val pointer: Color,
    val beam: Color,
    val ghost: Color,
    val accent: Color,
)

@Composable
internal fun foxPalette(night: Boolean): FoxPalette {
    if (night) {
        // Red-on-black preserves dark adaptation; distinctions rely on line style, not hue.
        val red = Color(0xFFFF3B30)
        val dim = Color(0xFF8E1F1A)
        return FoxPalette(Color.Black, red, dim, red, red, red, dim, red)
    }
    val c = MaterialTheme.colorScheme
    return FoxPalette(c.background, c.onBackground, c.onSurfaceVariant, c.primary, c.onBackground, c.tertiary, c.outline, c.secondary)
}

/** Screen angle for a true/magnetic azimuth on a north-up ring. */
private fun point(center: Offset, radius: Float, azimuthDeg: Double): Offset {
    val a = Math.toRadians(azimuthDeg)
    return Offset(center.x + radius * sin(a).toFloat(), center.y - radius * cos(a).toFloat())
}

/**
 * North-up ring of 72 sectors. Measured sectors are filled wedges whose length and opacity follow
 * the level on the sweep's common scale; visited-but-quiet sectors are a short tick; unvisited
 * sectors stay empty. The previous comparable sweep is a dashed outline. The beam is a bold open
 * bracket, the antenna pointer a solid needle, the estimate a hollow diamond.
 */
@Composable
internal fun FoxHuntRing(
    sweep: SweepSnapshot?,
    ghost: SweepSnapshot?,
    headingDeg: Double?,
    estimateBearingDeg: Double?,
    trueNorth: Boolean,
    palette: FoxPalette,
    description: String,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier.semantics { contentDescription = description }) {
        val center = Offset(size.width / 2, size.height / 2)
        // Rim ticks reach 10 dp and the beam bracket ~8 dp outside the outer circle: keep both
        // inside this composable's bounds so the ring never draws over neighbouring controls.
        val outer = (min(size.width, size.height) / 2 - RIM_MARGIN_DP.px(this)).coerceAtLeast(1f)
        val inner = outer * 0.38f
        val band = outer - inner
        // Guide circles and compass labels.
        drawCircle(palette.muted, outer, center, style = Stroke(1.px(this), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 8f))))
        drawCircle(palette.muted, inner, center, style = Stroke(1.px(this)))
        for (k in 0 until 12) {
            val az = k * 30.0
            drawLine(
                palette.muted,
                point(center, outer, az),
                point(center, outer + (if (k % 3 == 0) 10 else 5).px(this), az),
                1.5f.px(this),
            )
        }
        val paint =
            android.graphics.Paint().apply {
                isAntiAlias = true
                color = palette.text.toArgb()
                textSize = 14f.px(this@Canvas)
                textAlign = android.graphics.Paint.Align.CENTER
                isFakeBoldText = true
            }
        listOf(0.0 to (if (trueNorth) "N" else "N mag"), 90.0 to "E", 180.0 to "S", 270.0 to "W").forEach { (az, label) ->
            val p = point(center, inner - 14f.px(this), az)
            drawContext.canvas.nativeCanvas.drawText(label, p.x, p.y + paint.textSize / 3, paint)
        }
        val sectorWidth = 360.0 / (sweep?.sectors?.size ?: 72)
        sweep?.let { current ->
          current.sectors.forEachIndexed { i, s ->
            if (!s.visited) return@forEachIndexed
            val az = i * sectorWidth
            val b = current.brightness(i)
            if (b == null) {
                drawLine(palette.muted, point(center, inner, az), point(center, inner + band * 0.12f, az), 2f.px(this), StrokeCap.Round)
            } else {
                val r = inner + band * (0.15f + 0.85f * b)
                drawPath(wedge(center, inner, r, az - sectorWidth / 2 + 0.4, az + sectorWidth / 2 - 0.4), palette.lit.copy(alpha = 0.35f + 0.65f * b))
            }
          }
        }
        ghost?.let { g ->
            val path = Path()
            var started = false
            val width = 360.0 / g.sectors.size
            g.sectors.indices.forEach { i ->
                val b = g.brightness(i) ?: run { started = false; return@forEach }
                val p = point(center, inner + band * (0.15f + 0.85f * b), i * width)
                if (!started) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
                started = true
            }
            drawPath(path, palette.ghost, style = Stroke(2f.px(this), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 10f))))
        }
        (sweep?.beam as? BeamResult.Beam)?.let { beam ->
            val half = maxOf(beam.widthDeg, sectorWidth) / 2
            val r = outer + 4f.px(this)
            // Open bracket on the rim: shape, not colour, marks the beam.
            drawArc(
                palette.beam,
                (beam.azimuthDeg - half - 90).toFloat(),
                (2 * half).toFloat(),
                false,
                Offset(center.x - r, center.y - r),
                Size(2 * r, 2 * r),
                style = Stroke(if (beam.broad) 4f.px(this) else 7f.px(this), cap = StrokeCap.Butt, pathEffect = if (beam.broad) PathEffect.dashPathEffect(floatArrayOf(14f, 6f)) else null),
            )
            drawLine(palette.beam, point(center, r - 10f.px(this), beam.azimuthDeg), point(center, r + 10f.px(this), beam.azimuthDeg), 3f.px(this))
        }
        estimateBearingDeg?.let { az ->
            val p = point(center, outer - band * 0.5f, az)
            val d = 9f.px(this)
            val diamond = Path().apply {
                moveTo(p.x, p.y - d); lineTo(p.x + d, p.y); lineTo(p.x, p.y + d); lineTo(p.x - d, p.y); close()
            }
            drawPath(diamond, palette.accent, style = Stroke(2.5f.px(this)))
        }
        headingDeg?.let { az ->
            rotate(az.toFloat(), center) {
                val tip = Offset(center.x, center.y - outer + 2f.px(this))
                drawLine(palette.pointer, center, tip, 3f.px(this), StrokeCap.Round)
                val head = Path().apply {
                    moveTo(tip.x, tip.y)
                    lineTo(tip.x - 9f.px(this@Canvas), tip.y + 16f.px(this@Canvas))
                    lineTo(tip.x + 9f.px(this@Canvas), tip.y + 16f.px(this@Canvas))
                    close()
                }
                drawPath(head, palette.pointer)
            }
            drawCircle(palette.pointer, 5f.px(this), center)
        }
    }
}

private const val RIM_MARGIN_DP = 14f

private fun Int.px(scope: DrawScope) = this * scope.density

private fun Float.px(scope: DrawScope) = this * scope.density

private fun wedge(center: Offset, inner: Float, outer: Float, fromDeg: Double, toDeg: Double): Path =
    Path().apply {
        val steps = maxOf(2, ((toDeg - fromDeg) / 1.5).roundToInt())
        val a = point(center, inner, fromDeg)
        moveTo(a.x, a.y)
        for (k in 0..steps) {
            val p = point(center, outer, fromDeg + (toDeg - fromDeg) * k / steps)
            lineTo(p.x, p.y)
        }
        for (k in steps downTo 0) {
            val p = point(center, inner, fromDeg + (toDeg - fromDeg) * k / steps)
            lineTo(p.x, p.y)
        }
        close()
    }
