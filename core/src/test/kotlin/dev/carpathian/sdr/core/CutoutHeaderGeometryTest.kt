package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class CutoutHeaderGeometryTest {
    @Test
    fun pixelStylePunchHoleCanStartBelowTheTopEdge() {
        val hole = CutoutBounds(510, 22, 570, 94)
        val p =
            CutoutHeaderGeometry.plan(
                1080,
                100,
                listOf(hole),
                minHeight = 144,
                padding = 48,
                gap = 36,
                minSide = 288,
            )
        assertEquals(HeaderPlacement.BESIDE_CUTOUT, p.placement)
        assertEquals(0, p.rowTop)
        assertEquals(144, p.height)
        assertTrue(p.start.right <= hole.left - 36)
        assertTrue(p.end.left >= hole.right + 36)
        assertTrue(p.start.width >= 288 && p.end.width >= 288)
    }

    @Test
    fun cornerCutoutFallsBackBelowOnlyTheActualReservedStrip() {
        val p = CutoutHeaderGeometry.plan(393, 32, listOf(CutoutBounds(0, 0, 30, 32)))
        assertEquals(HeaderPlacement.BELOW_CUTOUT, p.placement)
        assertEquals(32, p.rowTop)
        assertEquals(80, p.height)
    }

    @Test
    fun missingHoleUsesOneNormalRowAndSideHoleUsesHorizontalOrigin() {
        val normal = CutoutHeaderGeometry.plan(393, 0, emptyList())
        assertEquals(HeaderPlacement.NORMAL, normal.placement)
        assertEquals(48, normal.height)
        val side =
            CutoutHeaderGeometry.plan(700, 0, listOf(CutoutBounds(0, 0, 32, 400)), originX = 32)
        assertEquals(HeaderPlacement.NORMAL, side.placement)
        assertEquals(48, side.height)
        assertTrue(side.start.left + 32 >= 32)
    }

    @Test
    fun wideTallMultipleOrUnavailableTopBoundsStayBelowCutout() {
        for (bounds in
            listOf(
                listOf(CutoutBounds(80, 0, 313, 64)),
                listOf(CutoutBounds(0, 0, 30, 64), CutoutBounds(363, 0, 393, 64)),
                emptyList(),
            )) {
            val p = CutoutHeaderGeometry.plan(393, 64, bounds)
            assertEquals(HeaderPlacement.BELOW_CUTOUT, p.placement)
            assertEquals(64, p.rowTop)
            assertEquals(112, p.height)
        }
    }

    @Test
    fun windowCoordinatesAreTranslatedAndAlreadyReservedTopIsNotDoubled() {
        val p =
            CutoutHeaderGeometry.plan(400, 40, listOf(CutoutBounds(290, 8, 310, 40)), originX = 100)
        assertEquals(HeaderPlacement.BESIDE_CUTOUT, p.placement)
        assertEquals(178, p.start.right)
        assertEquals(222, p.end.left)
        val below =
            CutoutHeaderGeometry.plan(
                400,
                40,
                listOf(CutoutBounds(290, 8, 310, 40)),
                originX = 100,
                originY = 60,
            )
        assertEquals(HeaderPlacement.NORMAL, below.placement)
        assertEquals(0, below.rowTop)
    }

    @Test
    fun sameInsetSizeWithDifferentBoundsProducesANewSafePlan() {
        val middle = CutoutHeaderGeometry.plan(393, 32, listOf(CutoutBounds(185, 8, 208, 32)))
        val corner = CutoutHeaderGeometry.plan(393, 32, listOf(CutoutBounds(0, 8, 23, 32)))
        assertEquals(HeaderPlacement.BESIDE_CUTOUT, middle.placement)
        assertEquals(HeaderPlacement.BELOW_CUTOUT, corner.placement)
    }

    @Test
    fun narrowWidthsNeverProduceNegativeMeasurementRegions() {
        for (width in 0..500) {
            val p =
                CutoutHeaderGeometry.plan(
                    width,
                    32,
                    listOf(CutoutBounds(width / 2 - 12, 8, width / 2 + 12, 32)),
                )
            assertTrue(p.start.left >= 0 && p.start.right <= width && p.start.width >= 0)
            assertTrue(p.end.left >= 0 && p.end.right <= width && p.end.width >= 0)
            if (p.placement == HeaderPlacement.BESIDE_CUTOUT) assertTrue(p.start.right < p.end.left)
            else assertTrue(p.rowTop >= 32)
        }
    }
}
