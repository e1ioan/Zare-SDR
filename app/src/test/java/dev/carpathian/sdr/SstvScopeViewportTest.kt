package dev.carpathian.sdr

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test

class SstvScopeViewportTest {
    private fun geometry(width: Int, height: Int, rows: Int = 2048): Triple<Float, Int, Int> {
        val scale =
            SstvScopeViewport.scale.computeScaleFactor(
                Size(640f, rows.toFloat()),
                Size(width.toFloat(), height.toFloat()),
            )
        assertEquals(scale.scaleX, scale.scaleY, 0f)
        val drawn = IntSize((640 * scale.scaleX).roundToInt(), (rows * scale.scaleY).roundToInt())
        val offset =
            SstvScopeViewport.alignment.align(drawn, IntSize(width, height), LayoutDirection.Ltr)
        assertEquals(0, offset.x)
        assertEquals(width, offset.x + drawn.width) // Both sides remain visible.
        assertEquals(
            height,
            offset.y + drawn.height,
        ) // The true newest row is always at the bottom.
        return Triple(scale.scaleX, offset.y, drawn.height)
    }

    @Test
    fun smallWindowAndFullscreenKeepSameWidthAndNewestRow() {
        val small = geometry(320, 100)
        val tall = geometry(320, 800)
        assertEquals(small.first, tall.first, 0f)
        assertEquals(-924, small.second)
        assertEquals(-224, tall.second)
        assertTrue(tall.second > small.second) // More older rows revealed at the top.
    }

    @Test
    fun landscapePreservesSignalSidesAndUniformScaling() {
        geometry(1000, 300)
    }

    @Test
    fun shortHistoryIsBottomAlignedWithoutInventedRowsOrStretching() {
        val short = geometry(320, 400, rows = 496)
        assertEquals(152, short.second)
        assertEquals(248, short.third)
    }
}
