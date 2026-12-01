package dev.carpathian.sdr.core.decoders.voice

import dev.carpathian.sdr.core.decoders.IqClock
import kotlin.test.*

class VoicePlaybackClockTest {
    private fun frame(index: Long, epoch: Long = 3, call: Long = 1) =
        VoiceDelivery(
            epoch,
            VoiceFrame(
                VoiceSource(IqClock("a", "s", 1024000, 433000000), 433000000),
                0,
                0,
                VoiceCall(1, 1, 2, 4, VoicePrivacy.CLEAR, true, call),
                index,
                ShortArray(160),
            ),
        )

    @Test
    fun missingCodecFramesKeepTheirTimeAndEpochCancelsPending() {
        val c = VoicePlaybackClock()
        assertNotNull(c.next(3, 1_000_000_000) { frame(0) })
        assertNull(c.next(3, 1_020_000_000) { frame(480) })
        assertTrue(c.hasPending())
        assertNull(c.next(3, 1_059_999_999) { error("bounded pending must not poll") })
        assertEquals(480, c.next(3, 1_060_000_000) { error("pending") }!!.frame.pcmIndex.toInt())
        assertNull(c.next(3, 1_061_000_000) { frame(640) })
        assertNull(c.next(4, 1_062_000_000) { null })
        assertFalse(c.hasPending())
        assertNull(c.next(4, 1_063_000_000) { frame(800, 3) })
    }

    @Test
    fun callsAndOutputStallsRebaseWithoutBursting() {
        val c = VoicePlaybackClock()
        assertNotNull(c.next(3, 0) { frame(16000) })
        assertNotNull(c.next(3, 10_000_000) { frame(0, call = 2) })
        assertNotNull(c.next(3, 1_000_000_000) { frame(160, call = 2) })
        assertNull(c.next(3, 1_001_000_000) { frame(320, call = 2) })
        assertNotNull(c.next(3, 1_020_000_000) { null })
    }

    @Test
    fun repeatedValidatedSuperframeBurstsKeepContinuousCodecCadence() {
        val clock = VoicePlaybackClock()
        val queue = ArrayDeque<VoiceDelivery>()
        val output = mutableListOf<Long>()
        var sf = 0
        var phase = 0
        for (ms in 0L..9200L step 8) {
            while (sf < 24 && ms >= 250 + sf * 360 + phase * 80) {
                val first = sf * 18 + if (phase == 0) 0 else 15
                val count = if (phase == 0) 15 else 3
                repeat(count) { queue.addLast(frame((first + it) * 160L)) }
                assertTrue(queue.size <= VoiceHost.AUDIO_CAPACITY)
                if (phase == 0) phase = 1
                else {
                    phase = 0
                    sf++
                }
            }
            clock.next(3, ms * 1_000_000) { queue.removeFirstOrNull() }?.let { output.add(ms) }
        }
        assertEquals(24 * 18, output.size)
        assertTrue(output.zipWithNext().all { (a, b) -> b - a in 16..24 })
    }
}
