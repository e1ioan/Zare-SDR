package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class ReceiverSettingsTest {
    @Test
    fun queuedBlocksKeepSettingsAcrossModeChangesAndRecycling() {
        val q = IqQueue(3, 8)
        val nfm = ReceiverSettings(DemodMode.NFM, 25000, true, -40)
        assertTrue(q.offer(byteArrayOf(1, 0), 2))
        assertTrue(q.offerWaiting(byteArrayOf(2, 0), 2, receiver = nfm))
        val first = q.take(1)!!
        assertEquals(DemodMode.WFM, first.receiver.mode)
        q.release(first)
        val second = q.take(1)!!
        assertEquals(nfm, second.receiver)
        q.release(second)
        repeat(6) {
            assertTrue(q.offer(byteArrayOf(3, 0), 2))
            val b = q.take(1)!!
            assertEquals(ReceiverSettings.DEFAULT, b.receiver)
            q.release(b)
        }
    }

    @Test
    fun modeSpecificBandwidthAndPlaybackSquelchAreValidated() {
        assertEquals(200000, ReceiverSettings(squelchEnabled = true).bandwidthHz)
        assertEquals(-120f, ReceiverSettings(squelchEnabled = true).nativeSquelch)
        assertEquals(-50f, ReceiverSettings(DemodMode.NFM, squelchEnabled = true).nativeSquelch)
        assertEquals(12500, ReceiverSettings(DemodMode.NFM).bandwidthHz)
        assertFailsWith<IllegalArgumentException> { ReceiverSettings(nfmBandwidthHz = 1000) }
        assertFailsWith<IllegalArgumentException> { ReceiverSettings(squelchDbfs = 0) }
    }
}
