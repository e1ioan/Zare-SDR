package dev.carpathian.sdr.core

data class CutoutBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

enum class HeaderPlacement {
    NORMAL,
    BESIDE_CUTOUT,
    BELOW_CUTOUT,
}

data class HeaderRegion(val left: Int, val right: Int) {
    val width
        get() = (right - left).coerceAtLeast(0)
}

data class CutoutHeaderPlan(
    val placement: HeaderPlacement,
    val rowTop: Int,
    val rowHeight: Int,
    val start: HeaderRegion,
    val end: HeaderRegion,
) {
    val height
        get() = rowTop + rowHeight
}

/**
 * All cutouts/safeTop are WINDOW pixels. Translate by the actual bar origin, including landscape
 * side insets. A punch hole need not touch y=0.
 */
object CutoutHeaderGeometry {
    fun plan(
        width: Int,
        safeTop: Int,
        cutouts: List<CutoutBounds>,
        originX: Int = 0,
        originY: Int = 0,
        minHeight: Int = 48,
        padding: Int = 16,
        gap: Int = 12,
        minSide: Int = 96,
    ): CutoutHeaderPlan {
        require(
            width >= 0 && safeTop >= 0 && minHeight > 0 && padding >= 0 && gap >= 0 && minSide >= 0
        )
        val pad = padding.coerceAtMost(width / 2)
        val normal = HeaderRegion(pad, width - pad)
        val reserved = (safeTop - originY).coerceAtLeast(0)
        val top = cutouts.filter { it.right > it.left && it.bottom > originY && it.top < safeTop }
        if (reserved == 0)
            return CutoutHeaderPlan(HeaderPlacement.NORMAL, 0, minHeight, normal, normal)
        if (top.size == 1) {
            val hole = top.single()
            val left = HeaderRegion(pad, (hole.left - originX - gap).coerceIn(pad, width - pad))
            val right =
                HeaderRegion((hole.right - originX + gap).coerceIn(pad, width - pad), width - pad)
            if (left.width >= minSide && right.width >= minSide) {
                return CutoutHeaderPlan(
                    HeaderPlacement.BESIDE_CUTOUT,
                    0,
                    maxOf(reserved, minHeight),
                    left,
                    right,
                )
            }
        }
        // Corner/wide/multiple cutouts, or bounds not yet available: stay below
        // the reserved strip. No-cutout phones have reserved=0 and a normal row.
        return CutoutHeaderPlan(HeaderPlacement.BELOW_CUTOUT, reserved, minHeight, normal, normal)
    }
}
