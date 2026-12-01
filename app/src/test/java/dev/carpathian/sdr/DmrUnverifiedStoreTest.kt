package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import org.junit.Assert.*
import org.junit.Test

class DmrUnverifiedStoreTest {
    @Test
    fun reviewHasIndependentBoundAndClearEpoch() {
        val source = VoiceSource(IqClock("rf", "segment", 1024000, 433000000), 433000000)
        val review = DmrUnverifiedStore()
        val verified = DmrMessageStore()
        val epoch = review.epoch()
        fun frame(n: Long) =
            VoiceUnverifiedFrame(
                source,
                1,
                1,
                1,
                VoiceDataPosition(n),
                VoiceDataPosition(n),
                VoiceFailedCheck.PACKET_CRC,
                1,
                3,
                1234,
                5678,
                7,
                byteArrayOf(0, 1),
            )
        repeat(101) { review.accept(frame(it.toLong()), epoch) }
        assertEquals(100, review.snapshot().size)
        assertEquals(100, review.snapshot().first().last.sample)
        assertTrue(verified.snapshot().messages.isEmpty())
        assertTrue(verified.snapshot().targets.isEmpty())
        review.clear()
        review.accept(frame(102), epoch)
        assertTrue(review.snapshot().isEmpty())
        review.accept(frame(103), review.epoch())
        assertEquals(1, review.snapshot().size)
    }
}
