package dev.carpathian.sdr

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class RdsCoordinatorTest {
    @Test
    fun disabledAndStaleSourceDataCannotStartDecoding() {
        val c = RdsCoordinator()
        c.beginSource("old")
        val old = c.ticket()
        assertFalse(c.offer("old", old, FloatArray(32), 32))
        c.setEnabled(true)
        assertFalse(c.offer("old", old, FloatArray(32), 32))
        val enabled = c.ticket()
        assertTrue(c.offer("old", enabled, FloatArray(32), 32))
        c.beginSource("new")
        c.endSource("old") // late previous receiver shutdown must not affect new source
        assertFalse(c.offer("old", c.ticket(), FloatArray(32), 32))
        assertTrue(c.offer("new", c.ticket(), FloatArray(32), 32))
        c.endSource("new")
        assertNull(c.snapshot().station)
    }

    @Test
    fun stoppingKeepsTheLastRdsStateForTheExport() {
        val c = RdsCoordinator()
        c.setEnabled(true)
        c.beginSource("rsp")
        val beforeStop = c.snapshot()
        c.endSource("rsp")
        c.endSource("rsp")
        assertEquals(beforeStop, c.endedSnapshot("rsp"))
        assertNull(c.endedSnapshot("other"))
        assertEquals("Stopped", c.snapshot().status)
    }

    @Test
    fun fixtureReachesDisplayAndRetuneClearsItBeforeOldWorkCanPublish() {
        val c = RdsCoordinator()
        c.setEnabled(true)
        c.beginSource("fixture")
        try {
            val file =
                listOf(
                        File(
                            "../core/src/test/resources/decoders/rds/mpx_256000_snr30_ppm0_offset0.wav"
                        ),
                        File(
                            "core/src/test/resources/decoders/rds/mpx_256000_snr30_ppm0_offset0.wav"
                        ),
                    )
                    .first { it.exists() }
            val bytes = file.readBytes()
            val data =
                FloatArray((bytes.size - 44) / 2) { i ->
                    ((bytes[45 + 2 * i].toInt() shl 8) or (bytes[44 + 2 * i].toInt() and 255))
                        .toShort() / 32768f
                }
            val token = c.ticket()
            var p = 0
            while (p < data.size) {
                val n = minOf(4096, data.size - p)
                assertTrue(c.offer("fixture", token, data.copyOfRange(p, p + n), n))
                p += n
                Thread.sleep(8)
            }
            val until = System.nanoTime() + 3_000_000_000
            while (
                c.snapshot().station?.radioTextComplete != true && System.nanoTime() < until
            ) Thread.sleep(5)
            assertTrue(data.size.toLong() - c.snapshot().mpxFrames in 0L..256000L)
            val progressDeadline = System.nanoTime() + 2_000_000_000L
            while (c.snapshot().recoveredBits == 0L && System.nanoTime() < progressDeadline) Thread
                .sleep(5)
            assertTrue(c.snapshot().recoveredBits > 0)
            assertNotNull(c.snapshot().rdsLevelDb)
            assertTrue(c.snapshot().groups >= 10)
            assertEquals("TEST FM", c.snapshot().station?.ps)
            assertEquals("HELLO FROM ZARE RDS", c.snapshot().station?.radioText)
            c.invalidateSource("fixture", "Waiting for source")
            assertEquals("TEST FM", c.snapshot().station?.ps)
            assertEquals("HELLO FROM ZARE RDS", c.snapshot().station?.radioText)
            assertTrue(c.snapshot().station!!.stale)
            assertFalse(c.offer("fixture", token, FloatArray(32), 32))
            // A same-frequency worker failure/restart retains only the completed display.
            assertFalse(c.offer("fixture", c.ticket(), FloatArray(4097), 4097))
            assertEquals("HELLO FROM ZARE RDS", c.snapshot().station?.radioText)
            assertTrue(c.offer("fixture", c.ticket(), FloatArray(32), 32))
            c.invalidate("RF gain changed", keepText = true)
            assertEquals("HELLO FROM ZARE RDS", c.snapshot().station?.radioText)
            c.invalidate("Retuning")
            assertNull(c.snapshot().station)
            assertFalse(c.snapshot().locked)
            assertEquals(0L, c.snapshot().mpxFrames)
            assertEquals(0L, c.snapshot().groups)
            assertEquals(0L, c.snapshot().invalidBlocks)
            assertFalse(c.offer("fixture", token, FloatArray(4096), 4096))
            Thread.sleep(30)
            assertNull(c.snapshot().station)
            c.setEnabled(false)
            assertFalse(c.snapshot().enabled)
        } finally {
            c.endSource("fixture")
        }
    }
}
