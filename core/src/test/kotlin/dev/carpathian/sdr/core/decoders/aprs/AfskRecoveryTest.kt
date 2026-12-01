package dev.carpathian.sdr.core.decoders.aprs

import dev.carpathian.sdr.core.WavPcmReader
import java.io.File
import kotlin.test.*

/** Public, independently encoded Dire Wolf audio; no private recording is bundled. */
class AfskRecoveryTest {
    private val fixtureRoot = File("src/test/resources/decoders/aprs")
    private val expected = File(fixtureRoot, "expected-wire.hex").readLines()

    private fun audio(rate: Int): FloatArray =
        WavPcmReader(File(fixtureRoot, "direwolf-$rate.wav")).use { reader ->
            FloatArray(reader.info.frames.toInt()).also { pcm ->
                var at = 0
                val block = FloatArray(2048)
                while (true) {
                    val count = reader.read(block)
                    if (count == 0) break
                    block.copyInto(pcm, at, 0, count)
                    at += count
                }
                assertEquals(pcm.size, at)
            }
        }

    private fun echo(pcm: FloatArray, delay: Int): FloatArray =
        FloatArray(pcm.size) { pcm[it] + if (it >= delay) 0.8f * pcm[it - delay] else 0f }

    private fun decode(pcm: FloatArray, rate: Int, chunk: Int): List<AprsEvent.Packet> {
        val engine = AprsEngine()
        val packets = ArrayList<AprsEvent.Packet>()
        val clock = PacketSource("recovery-fixture", "one", rate)
        var at = 0
        while (at < pcm.size) {
            val count = minOf(chunk, pcm.size - at)
            packets +=
                engine
                    .process(pcm.copyOfRange(at, at + count), count, at.toLong(), clock)
                    .filterIsInstance<AprsEvent.Packet>()
            at += count
        }
        engine.finish()
        return packets
    }

    private fun wire(packets: List<AprsEvent.Packet>): List<String> =
        packets.map { packet ->
            packet.frame.copyWire().joinToString("") { "%02x".format(it.toInt() and 255) }
        }

    @Test
    fun delayedPathDoesNotCloseTheSymbolEye() {
        // A delayed audio path is a deterministic frequency-selective channel, not a local encoder.
        // At 64 kHz, the previous single-level detector recovers only 2/8 of these exact frames.
        for (rate in listOf(44100, 48000, 64000)) {
            val pcm = echo(audio(rate), (rate * 0.000375).toInt())
            assertEquals(expected, wire(decode(pcm, rate, 2048)), "rate=$rate")
        }
    }

    @Test
    fun hypothesesDoNotDuplicateFramesOrHideRealRepetitions() {
        val rate = 64000
        val pcm = echo(audio(rate), 24)
        assertEquals(expected + expected, wire(decode(pcm + pcm, rate, 2048)))
    }

    @Test
    fun recoveredFramesAndOriginalClockAreIndependentOfCallerChunks() {
        val rate = 64000
        val pcm = echo(audio(rate), 24)
        val reference = decode(pcm, rate, 2048)
        assertEquals(expected, wire(reference))
        for (chunk in listOf(7, 53, 8192)) {
            val packets = decode(pcm, rate, chunk)
            assertEquals(expected, wire(packets), "chunk=$chunk")
            assertEquals(
                reference.map { it.observedFlagEndSample },
                packets.map { it.observedFlagEndSample },
            )
        }
    }
}
