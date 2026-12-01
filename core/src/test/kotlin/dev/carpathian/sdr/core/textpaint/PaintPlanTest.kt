package dev.carpathian.sdr.core.textpaint

import kotlin.math.*
import kotlin.test.*

class PaintPlanTest {
    @Test
    fun rowOrderColumnCentresAndBlockBoundaries() {
        val spec = PaintSpec.RF_BLOCK.copy(rows = 3)
        for (row in 0..2) {
            val text = TextBitmap.fromRows(*Array(3) { if (it == row) "##.###" else "......" })
            val p = PaintPlan(text, PaintTarget.RF, spec, 2)
            val sig = PaintedSignal(p)
            val i = FloatArray(p.lengths.first())
            val q = FloatArray(i.size)
            sig.read(0, i.size, i, q)
            val k = 3500
            val hz =
                atan2(
                    (q[k] * i[k - 1] - i[k] * q[k - 1]).toDouble(),
                    (i[k] * i[k - 1] + q[k] * q[k - 1]).toDouble(),
                ) * IQ_RATE / (2 * PI)
            assertEquals(spec.rowHz(row, 3), hz, .06)
            assertEquals(0f, i.first())
            assertEquals(0f, q.last())
            assertTrue(hypot(i[7168], q[7168]) < .001) // blank column 2, centre at 7 ms
            val re = FloatArray(701)
            val im = FloatArray(701)
            sig.read(357, re.size, re, im)
            for (j in re.indices) {
                assertEquals(i[357 + j], re[j], 1e-6f)
                assertEquals(q[357 + j], im[j], 1e-6f)
            }
        }
    }

    @Test
    fun splitsDoNotLoseInkAndLengthIsExplicit() {
        val long = TextBitmap.fromRows("##.######..#######.".repeat(60))
        val sections = long.split(32)
        assertTrue(
            sections.all {
                it.columns <= 32 && !it.columnIsBlank(0) && !it.columnIsBlank(it.columns - 1)
            }
        )
        assertEquals(
            (0 until long.columns).count { !long.columnIsBlank(it) },
            sections.sumOf { s -> (0 until s.columns).count { !s.columnIsBlank(it) } },
        )
        val p =
            PaintPlan(
                TextBitmap.fromRows("#".repeat(200)),
                PaintTarget.RF,
                PaintSpec.RF_SCRIPT.copy(rows = 1, maxColumns = 17),
                2,
            )
        assertEquals(12, p.pieces.size)
        assertTrue(p.minimumSeconds > 2)
        assertFailsWith<IllegalArgumentException> { p.validate() }
        assertFailsWith<IllegalArgumentException> {
            PaintPlan(
                TextBitmap.fromRows("...."),
                PaintTarget.RF,
                PaintSpec.RF_BLOCK.copy(rows = 1),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            PaintPlan(
                TextBitmap.fromRows("#"),
                PaintTarget.WAV,
                PaintSpec.AUDIO_BLOCK.copy(rows = 1, centerHz = 25000.0),
            )
        }
    }

    @Test
    fun fractionalAudioCycleUsesTheOriginalClock() {
        val p =
            PaintPlan(
                TextBitmap.fromRows("#####"),
                PaintTarget.NFM,
                PaintSpec.AUDIO_BLOCK.copy(rows = 1, columnMs = 10.25),
                2,
            )
        assertEquals(3444, p.lengths.single())
        assertEquals(22644L, p.timeline()[1].start)
        assertEquals(2L * IQ_RATE, p.frames)
        assertEquals((3444.0 * IQ_RATE / AUDIO_RATE).roundToInt(), p.hint.length)
    }
}
