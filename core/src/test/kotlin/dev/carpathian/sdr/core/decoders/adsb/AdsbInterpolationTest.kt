package dev.carpathian.sdr.core.decoders.adsb

import dev.carpathian.sdr.core.decoders.IqClock
import java.io.File
import kotlin.math.roundToInt
import kotlin.test.*
import org.junit.Test

class AdsbInterpolationTest {
    private val root = File("src/test/resources/decoders/adsb/interpolation")
    private val payloads =
        listOf(
            "8D4840D6202CC371C32CE0576098",
            "8D40621D58C382D690C8AC2863A7",
            "8D40621D58C386435CC412692AD6",
            "8D485020994409940838175B284F",
        )

    private fun decode(
        bytes: ByteArray,
        rate: Int,
        chunk: Int,
        origin: Long,
    ): List<AdsbEvent.Frame> {
        val clock = IqClock("interpolation", "0", rate, 1090000000)
        val frames = mutableListOf<AdsbEvent.Frame>()
        AdsbIqEngine().use { engine ->
            var at = 0
            while (at < bytes.size / 2) {
                val n = minOf(chunk, bytes.size / 2 - at)
                frames +=
                    engine
                        .process(bytes.copyOfRange(at * 2, (at + n) * 2), n, origin + at, clock)
                        .filterIsInstance<AdsbEvent.Frame>()
                at += n
            }
            frames += engine.finish().filterIsInstance<AdsbEvent.Frame>()
        }
        return frames
    }

    @Test
    fun bandLimitedPulsesRecoverAtBothClocksWithoutLosingFrameIdentityOrSourceTiming() {
        for (rate in listOf(2000000, 2048000)) {
            val bytes = root.resolve("smeared-$rate.cu8").readBytes()
            val origin = (1L shl 32) + 511
            val ordinary = decode(bytes, rate, 16384, origin)
            val split = decode(bytes, rate, 37, origin)
            assertEquals(List(16) { payloads[it % 4] }, ordinary.map { it.decoded.frame.hex })
            fun fingerprint(events: List<AdsbEvent.Frame>) =
                events.map {
                    listOf(
                        it.preambleSample,
                        it.observedSample,
                        it.decoded.frame.hex,
                        it.decoded.report,
                    )
                }
            assertEquals(fingerprint(ordinary), fingerprint(split))
            for ((scene, event) in ordinary.withIndex()) {
                assertEquals("CRC", event.decoded.parity)
                assertEquals(rate, event.source.sampleRate)
                assertTrue(
                    event.preambleSample in origin + scene * 1024 until origin + (scene + 1) * 1024
                )
                assertTrue(
                    event.observedSample in event.preambleSample until origin + (scene + 1) * 1024
                )
            }
        }
    }

    @Test
    fun extraPhaseHypothesesDoNotAcceptCorruptCrcOrFabricateTruncatedTail() {
        for (rate in listOf(2000000, 2048000)) {
            assertTrue(
                decode(root.resolve("bad-crc-$rate.cu8").readBytes(), rate, 127, 0).isEmpty()
            )
            val truncated = root.resolve("smeared-$rate.cu8").readBytes().copyOf(300 * 2)
            assertTrue(decode(truncated, rate, 31, 0).isEmpty())
        }
    }

    @Test
    fun sustainedBroadbandNoiseDoesNotFloodCandidateCallbacks() {
        val count = 524288
        val rng = java.util.Random(17)
        val bytes =
            ByteArray(count * 2) {
                (127.5 + rng.nextGaussian() * 25).roundToInt().coerceIn(0, 255).toByte()
            }
        val clock = IqClock("noise", "0", 2048000, 1090000000)
        AdsbIqEngine().use { engine ->
            for (at in 0 until count step 16384) {
                val events =
                    engine.process(
                        bytes.copyOfRange(at * 2, (at + 16384) * 2),
                        16384,
                        at.toLong(),
                        clock,
                    )
                assertTrue(events.none { it is AdsbEvent.Frame })
            }
            assertTrue(engine.finish().none { it is AdsbEvent.Frame })
            // A hypothesis-count bound is deterministic; wall-clock performance is not.
            assertTrue(engine.candidates < count / 8, "Noise caused ${engine.candidates} callbacks")
        }
    }
}
