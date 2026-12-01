package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class IqQueueLiveTest {
    @Test
    fun liveOverrunEvictsOnlyQueuedAudioAndMarksNextBlockBeforePublication() {
        val q = IqQueue(2, 8)
        val bytes = byteArrayOf(1, 2, 3, 4)
        q.offerLive(bytes, 4)
        val held = q.take(1)!!
        q.offerLive(bytes, 4)
        q.offerLive(bytes, 4)
        var callback = false
        val drop =
            q.offerLive(
                byteArrayOf(9, 0, 9, 0),
                4,
                offsetHz = 12,
                sourceEpoch = 7,
                packetEpoch = 8,
                acarsEpoch = 9,
            ) {
                callback = true
                assertNull(q.take(0))
                assertEquals(4L, it.complexSamples)
                assertEquals(1, held.bytes[0].toInt())
            }
        assertTrue(callback)
        assertEquals(2, drop.blocks)
        assertEquals(4L, drop.complexSamples)
        val latest = q.take(1)!!
        assertEquals(9, latest.bytes[0].toInt())
        assertTrue(latest.discontinuity)
        assertEquals(12, latest.offsetHz)
        assertEquals(7L, latest.sourceEpoch)
        assertEquals(8L, latest.packetEpoch)
        assertEquals(9L, latest.acarsEpoch)
        q.release(held)
        q.release(latest)
    }

    @Test
    fun evictedControlMarkerIsPropagatedWithoutInventingSampleLoss() {
        val q = IqQueue(1, 8)
        q.offerLive(ByteArray(0), 0, discontinuity = true)
        val d = q.offerLive(byteArrayOf(5, 0), 2)
        assertEquals(1, d.blocks)
        assertEquals(0L, d.complexSamples)
        val b = q.take(1)!!
        assertTrue(b.discontinuity)
        q.release(b)
        q.offerLive(byteArrayOf(6, 0), 2)
        val c = q.take(1)!!
        assertFalse(c.discontinuity)
        q.release(c)
    }

    @Test
    fun slowConsumerDoesNotBlockProducerOrOverwriteItsOwnedInput() {
        val q = IqQueue(6, 8)
        q.offerLive(byteArrayOf(42, 0), 2)
        val held = q.take(1)!!
        var dropped = 0L
        repeat(1000) {
            dropped += q.offerLive(byteArrayOf((it % 100).toByte(), 0), 2).complexSamples
        }
        assertEquals(42, held.bytes[0].toInt())
        assertTrue(dropped > 0)
        var queued = 0
        var marker = false
        while (true) {
            val b = q.take(0) ?: break
            queued++
            marker = marker || b.discontinuity
            q.release(b)
        }
        assertEquals(1000L, dropped + queued)
        assertTrue(marker)
        q.release(held)
    }

    @Test
    fun failedRecordingBoundaryCallbackRecyclesProducerStorage() {
        val q = IqQueue(1, 8)
        repeat(20) {
            q.offerLive(byteArrayOf(1, 0), 2)
            assertFailsWith<IllegalStateException> {
                q.offerLive(byteArrayOf(2, 0), 2) { error("boundary failed") }
            }
            q.offerLive(byteArrayOf(3, 0), 2)
            val b = q.take(1)!!
            q.release(b)
        }
    }
}
