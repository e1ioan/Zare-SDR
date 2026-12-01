package dev.carpathian.sdr.core.decoders.acars

import dev.carpathian.sdr.core.decoders.*
import kotlin.random.Random
import kotlin.test.*
import org.junit.Test

/** Compare the complete published output AND rejection counters to frozen release 0.35. */
class AcarsOptimizationTest {
    private fun key(e: PacketOutput): String =
        when (e) {
            is PacketOutput.Data -> {
                val r = e.report as AcarsIqReport
                val b = r.block
                "${r.channelHz}|${r.source}|${r.observedSample}|${r.signalSampleTwice}|${b.source}|${b.observedSample}|" +
                    b.rawBytes.joinToString("") { "%02x".format(it.toInt() and 255) }
            }
            is PacketOutput.Gap -> "gap:${e.reason}"
            PacketOutput.End -> "end"
        }

    @Test
    fun iqOutputsAndRejectionCountersExactlyMatch035() {
        val eu = AviationPresets.EUROPE_ACARS.acarsPlan()
        val cases =
            listOf(
                Triple(eu, 1024000, 16384),
                Triple(eu, 2048000, 4093),
                Triple(AviationPresets.NORTH_AMERICA_ACARS.acarsPlan(), 2048000, 16384),
                Triple(
                    AcarsChannelPlan(
                        "eight",
                        (0..7).map { 131500000L + it * 25000 },
                        131800000,
                        1024000,
                    ),
                    1024000,
                    997,
                ),
            )
        for ((p, rate, chunk) in cases) {
            val iq = AcarsIqFixtures.generate(p, rate)
            val a = AcarsIqEngine(p)
            val b = AcarsIqEngine035Reference(p)
            var first = 5_000_000_001L
            var clock = IqClock("compare", "one", rate, p.centerHz, 1_700_000_000_000)
            var at = 0
            var reset = false
            while (at < iq.size / 2) {
                val n = minOf(chunk, iq.size / 2 - at)
                val block = iq.copyOfRange(at * 2, (at + n) * 2)
                assertEquals(
                    b.process(block, n, first, clock).map(::key),
                    a.process(block, n, first, clock).map(::key),
                    "${p.id} tick=$first",
                )
                assertEquals(b.acceptedBlocks, a.acceptedBlocks)
                assertEquals(b.rejectedCandidates, a.rejectedCandidates)
                first += n
                at += n
                // Preserve equivalent explicit all-channel reset, clock gap and metadata change
                // behavior.
                if (!reset && at > iq.size / 4) {
                    a.reset()
                    b.reset()
                    first += 13
                    clock = clock.copy(segmentId = "after-gap")
                    reset = true
                }
            }
            assertEquals(b.finish().map(::key), a.finish().map(::key))
            assertEquals(b.acceptedBlocks, a.acceptedBlocks)
            assertEquals(b.rejectedCandidates, a.rejectedCandidates)
        }
    }

    @Test
    fun pcmSchedulingIsExactlyEquivalentAtEveryAdvertisedRate() {
        val random = Random(35)
        for (rate in AcarsEngine.RATES) {
            // Independent waveform interpolation also exercises fractional symbol positions.
            val original = AcarsIqFixtures.audio[0]
            val pcm =
                FloatArray((original.size.toLong() * rate / 12000).toInt()) { n ->
                    val t = n * 12000.0 / rate
                    val k = t.toInt()
                    (original[k] +
                            (original[minOf(k + 1, original.lastIndex)] - original[k]) * (t - k))
                        .toFloat()
                }
            val a = AcarsEngine()
            val b = AcarsEngine035Reference()
            val clock = PacketClock("pcm", "one", rate)
            var at = 0
            fun keys(r: List<AcarsBlock>) =
                r.map { "${it.observedSample}|${it.source}|" + it.rawBytes.toList() }
            while (at < pcm.size) {
                val n = minOf(random.nextInt(1, 8193), pcm.size - at)
                val block = pcm.copyOfRange(at, at + n)
                assertEquals(
                    keys(b.process(block, n, at.toLong(), clock)),
                    keys(a.process(block, n, at.toLong(), clock)),
                )
                assertEquals(b.rejectedCandidates, a.rejectedCandidates)
                assertEquals(b.acceptedBlocks, a.acceptedBlocks)
                at += n
            }
            assertEquals(keys(b.finish()), keys(a.finish()))
        }
    }

    @Test
    fun noiseAndMalformedInputRemainEquivalent() {
        val p = AviationPresets.EUROPE_ACARS.acarsPlan()
        val a = AcarsIqEngine(p)
        val b = AcarsIqEngine035Reference(p)
        val c = IqClock("noise", "one", p.preferredRate, p.centerHz)
        val random = Random(55)
        repeat(64) { n ->
            val iq = ByteArray(32768).also { random.nextBytes(it) }
            val at = n * 16384L
            assertEquals(
                b.process(iq, 16384, at, c).map(::key),
                a.process(iq, 16384, at, c).map(::key),
            )
        }
        assertFailsWith<IllegalArgumentException> { a.process(ByteArray(2), 2, 1048576, c) }
        assertFailsWith<IllegalArgumentException> { b.process(ByteArray(2), 2, 1048576, c) }
        assertEquals(b.rejectedCandidates, a.rejectedCandidates)
        assertEquals(b.finish().map(::key), a.finish().map(::key))
    }
}
