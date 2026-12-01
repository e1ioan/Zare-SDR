package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.WavPcmReader
import java.io.File
import kotlin.test.*

class PdRecoveryFrameTest {
    private fun decode(
        chunk: Int = 701,
        fade: Boolean = true,
        badVis: Boolean = false,
        skip: Long = 0,
        stop: Long = Long.MAX_VALUE,
        cancel: Boolean = false,
        reset: Boolean = false,
    ): List<DecoderOutput> {
        val events = mutableListOf<DecoderOutput>()
        val session =
            SstvDecoder().open { event ->
                if (event is DecoderOutput.Image && event.disposition == Disposition.PROGRESS)
                    events.removeAll {
                        it is DecoderOutput.Image &&
                            it.kind == event.kind &&
                            it.disposition == Disposition.PROGRESS
                    }
                events.add(event)
            }
        val origin = 48000L
        val file = File(javaClass.getResource("/decoders/pd50-16000.wav")!!.toURI())
        WavPcmReader(file).use { reader ->
            session.reset(DecoderClock(16000, 16000, origin + skip), "fixture")
            val pcm = FloatArray(chunk)
            while (reader.positionFrames < minOf(stop, reader.info.frames)) {
                val first = reader.positionFrames
                var n = 0
                val target = minOf(chunk.toLong(), stop - first, reader.info.frames - first).toInt()
                while (n < target) {
                    val part = FloatArray(minOf(2048, target - n))
                    val count = reader.read(part)
                    if (count == 0) break
                    part.copyInto(pcm, n, 0, count)
                    n += count
                }
                if (n == 0) break
                val offset = (skip - first).coerceIn(0, n.toLong()).toInt()
                if (offset == n) continue
                if (fade)
                    repeat(n) { i ->
                        // Remove one sync pulse after the validated VIS. The next pulses
                        // remain usable by recovery, while strict PD must report lost sync.
                        if (first + i in 20720L..21184L) pcm[i] = 0f
                    }
                if (badVis) repeat(n) { i -> if (first + i in 13600L until 14080L) pcm[i] = 0f }
                session.process(pcm.copyOfRange(offset, n), n - offset, origin + first + offset)
            }
        }
        if (reset) session.reset(DecoderClock(16000, 16000, 9000000), "retune")
        if (!cancel) {
            session.endOfInput()
            session.endOfInput()
        }
        session.close()
        return events
    }

    @Test
    fun lostPdSyncRetainsVisAlignedRecoveryAndExactChunkClocks() {
        fun image(events: List<DecoderOutput>) =
            events.filterIsInstance<DecoderOutput.Image>().last { it.kind == ImageKind.FRAME }
        val events = decode()
        val a = image(events)
        val b = image(decode(chunk = 137))
        val large = image(decode(chunk = 32768))
        val detected = events.filterIsInstance<DecoderOutput.Detected>().single()
        assertTrue(
            events
                .filterIsInstance<DecoderOutput.Image>()
                .filter { it.kind == ImageKind.FRAME }
                .all { it.firstTick == detected.firstTick },
            "Recovered frames must pass the coordinator detection gate",
        )
        assertEquals("PD50", a.frame.mode)
        assertTrue(a.frame.rows in 250..256)
        assertEquals(Disposition.PARTIAL, a.disposition)
        assertTrue(a.reason.contains("Timing extrapolated"))
        assertEquals(48000L, a.sourceClock.sourceFirstSample)
        assertTrue(a.firstTick >= 48000)
        assertEquals(
            1,
            events.filterIsInstance<DecoderOutput.Image>().count {
                it.kind == ImageKind.FRAME && it.disposition != Disposition.PROGRESS
            },
            "Strict sync loss must not prematurely end the transmission",
        )
        assertEquals(a.firstTick, large.firstTick)
        assertEquals(a.lastTick, large.lastTick)
        assertContentEquals(a.frame.copyPixels(), large.frame.copyPixels())
        assertEquals(a.firstTick, b.firstTick)
        assertEquals(a.lastTick, b.lastTick)
        assertContentEquals(a.frame.copyPixels(), b.frame.copyPixels())
        assertTrue(
            events.none { it is DecoderOutput.Image && it.disposition == Disposition.COMPLETE }
        )
    }

    @Test
    fun healthyPdStillHasOneStrictCompleteFrame() {
        val images =
            decode(fade = false).filterIsInstance<DecoderOutput.Image>().filter {
                it.kind == ImageKind.FRAME && it.disposition != Disposition.PROGRESS
            }
        assertEquals(1, images.size)
        assertEquals(Disposition.COMPLETE, images.single().disposition)
        assertEquals("All line pairs synchronized", images.single().reason)
    }

    @Test
    fun headerlessRecoveryDoesNotInventAnAlignedFrame() {
        val events = decode(skip = 32000, stop = 160000)
        assertTrue(events.any { it is DecoderOutput.Image && it.kind == ImageKind.RECOVERY_SCOPE })
        assertTrue(events.none { it is DecoderOutput.Image && it.kind == ImageKind.FRAME })
    }

    @Test
    fun invalidVisDoesNotPromoteScopeToFrame() {
        val events = decode(fade = false, badVis = true, stop = 160000)
        assertTrue(events.none { it is DecoderOutput.Image && it.kind == ImageKind.FRAME })
    }

    @Test
    fun truncatedRecoveryRemainsPartialWithOriginalClock() {
        val images = decode(stop = 160000).filterIsInstance<DecoderOutput.Image>()
        val last = images.last { it.kind == ImageKind.FRAME }
        assertEquals(Disposition.PARTIAL, last.disposition)
        assertTrue(last.frame.rows in 3..255)
        assertTrue(last.lastTick < 48000 + 160000)
        assertTrue(images.none { it.disposition == Disposition.COMPLETE })
    }

    @Test
    fun retuneAndCancellationRetireRecoveryWithoutFabricatingCompletion() {
        for (events in
            listOf(decode(stop = 160000, cancel = true), decode(stop = 160000, reset = true))) {
            val frames =
                events.filterIsInstance<DecoderOutput.Image>().filter { it.kind == ImageKind.FRAME }
            assertTrue(
                frames.last().disposition in listOf(Disposition.PARTIAL, Disposition.CANCELLED)
            )
            assertTrue(frames.none { it.disposition == Disposition.COMPLETE })
            assertTrue(frames.all { it.sourceClock.sourceFirstSample == 48000L })
        }
    }
}
