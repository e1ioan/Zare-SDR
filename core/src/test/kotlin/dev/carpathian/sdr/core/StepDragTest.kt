package dev.carpathian.sdr.core

import kotlin.test.*

class StepDragTest {
    @Test
    fun offGridMovementUsesNextGridPointInEitherDirection() {
        assertEquals(433925000L, TuningGrid.stepped(433923000, 1, 12500, DemodMode.NFM))
        assertEquals(433912500L, TuningGrid.stepped(433923000, -1, 12500, DemodMode.NFM))
        assertEquals(433937500L, TuningGrid.stepped(433923000, 2, 12500, DemodMode.NFM))
        assertEquals(433900000L, TuningGrid.stepped(433923000, -2, 12500, DemodMode.NFM))
    }

    @Test
    fun pmrOriginRemainsAlignedButBothEdgesCanBeCrossed() {
        assertEquals(446006250L, TuningGrid.stepped(446000000, 1, 12500, DemodMode.NFM))
        assertEquals(446018750L, TuningGrid.stepped(446006250, 1, 12500, DemodMode.NFM))
        assertEquals(446206250L, TuningGrid.stepped(446193750, 1, 12500, DemodMode.NFM))
        assertEquals(445993750L, TuningGrid.stepped(446006250, -1, 12500, DemodMode.NFM))
        var upward = 446193750L
        var downward = 446006250L
        repeat(40) {
            val nextUp = TuningGrid.stepped(upward, 1, 12500, DemodMode.NFM)
            val nextDown = TuningGrid.stepped(downward, -1, 12500, DemodMode.NFM)
            assertTrue(nextUp > upward)
            assertTrue(nextDown < downward)
            upward = nextUp
            downward = nextDown
        }
        assertEquals(23987500L, TuningGrid.stepped(24000000, -1, 12500, DemodMode.NFM))
        assertEquals(1000L, TuningGrid.stepped(1000, -1, 12500, DemodMode.NFM))
        assertEquals(1766012500L, TuningGrid.stepped(1766000000, 1, 12500, DemodMode.NFM))
        assertEquals(2200000000L, TuningGrid.stepped(2200000000, 1, 12500, DemodMode.NFM))
    }
}
