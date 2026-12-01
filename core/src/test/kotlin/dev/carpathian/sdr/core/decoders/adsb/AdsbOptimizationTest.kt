package dev.carpathian.sdr.core.decoders.adsb

import dev.carpathian.sdr.core.decoders.IqClock
import java.io.File
import java.util.Random
import kotlin.test.*

class AdsbOptimizationTest {
    private fun fingerprint(events: List<AdsbEvent>) = events.map {
        when (it) {
            is AdsbEvent.Frame -> "${it.preambleSample}:${it.observedSample}:${it.decoded.frame.hex}:${it.decoded.parity}:${it.decoded.report}"
            is AdsbEvent.Gap -> "gap:${it.reason}"
            is AdsbEvent.End -> "end:${it.nextSample}"
        }
    }

    @Test fun unifiedRawInputIsIndependentOfBlocksAtBothActualRates() {
        val random = Random(1090)
        val scenes = mutableListOf<Pair<Int, ByteArray>>()
        for (name in listOf("clean-2000000", "clean-2048000", "impaired-2048000", "stress-2048000"))
            scenes.add(name.substringAfterLast('-').toInt() to File("src/test/resources/decoders/adsb/$name.cu8").readBytes())
        scenes.add(2048000 to ByteArray(131072).also(random::nextBytes))
        for ((rate, bytes) in scenes) for (origin in listOf(0L, (1L shl 32) + 511)) {
            var expected: List<String>? = null
            var counts: List<Long>? = null
            for (chunk in listOf(127, 16384)) AdsbIqEngine().use { engine ->
                val events = ArrayList<AdsbEvent>()
                val clock = IqClock("test", "same", rate, 1090000000)
                var at = 0
                while (at < bytes.size / 2) {
                    val count = minOf(chunk, bytes.size / 2 - at)
                    events += engine.process(bytes.copyOfRange(at*2, (at+count)*2), count, origin+at, clock)
                    at += count
                }
                events += engine.finish()
                val actual = fingerprint(events)
                val actualCounts = listOf(engine.candidates, engine.frames, engine.crcFailures, engine.unverifiedParity, engine.unsupported)
                if (expected == null) { expected = actual; counts = actualCounts }
                else { assertEquals(expected, actual); assertEquals(counts, actualCounts) }
            }
        }
    }

    @Test fun magnitudeEntryRejectsInvalidInputBeforeStartingNativeState() {
        val clock = IqClock("test", "same", 2048000, 1090000000)
        AdsbIqEngine().use { engine ->
            assertFailsWith<IllegalArgumentException> { engine.processMagnitudes(doubleArrayOf(Double.NaN), 1, 0, clock) }
            assertEquals(0L, engine.frames)
            assertEquals(0L, engine.candidates)
            val out = engine.processMagnitudes(doubleArrayOf(0.0), 1, 0, clock) + engine.finish()
            assertEquals(1, out.count { it is AdsbEvent.End })
        }
    }
}
