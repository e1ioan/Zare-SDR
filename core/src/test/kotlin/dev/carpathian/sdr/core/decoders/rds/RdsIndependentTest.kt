package dev.carpathian.sdr.core.decoders.rds

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.*

/** Upstream PiFmRds fixtures: no Zare encoder or RdsCheck in the oracle path. */
class RdsIndependentTest {
    private fun resource(name: String): ByteArray =
        (javaClass.classLoader.getResourceAsStream("decoders/rds/$name")
                ?: File("core/src/test/resources/decoders/rds/$name").inputStream())
            .use {
                val bytes = it.readNBytes(6_000_045)
                require(bytes.size <= 6_000_044) { "Oversized fixture" }
                bytes
            }

    private fun bits(name: String) =
        String(resource(name))
            .filter { it == '0' || it == '1' }
            .map { (it - '0').toByte() }
            .toByteArray()

    private fun station(events: List<RdsEvent>, rt: String) =
        events.filterIsInstance<RdsEvent.Station>().firstOrNull {
            !it.value.stale &&
                it.value.pi == 0xD3C2 &&
                it.value.ps == "PIFM RDS" &&
                it.value.psComplete &&
                it.value.radioText == rt &&
                it.value.radioTextComplete &&
                it.value.pty == 0 &&
                it.value.tp == true &&
                it.value.ta == true
        }
            ?: fail(
                "Independent encoder station not recovered; groups=" +
                    events.filterIsInstance<RdsEvent.Status>().lastOrNull()?.validGroups
            )

    @Test
    fun upstreamEncoderAGroupVectors() {
        val events = mutableListOf<RdsEvent>()
        RdsBitstreamEngine(events::add).use { e ->
            e.start(MpxOrigin("oracle", "a", 0, 171000))
            e.bits(bits("pifmrds_a.bits"))
            e.endOfInput()
        }
        station(events, "INDEPENDENT RDS")
        assertEquals(110, events.filterIsInstance<RdsEvent.Status>().last().validGroups)
    }

    @Test
    fun upstreamCrcBGroupVectors() {
        val events = mutableListOf<RdsEvent>()
        RdsBitstreamEngine(events::add).use { e ->
            e.start(MpxOrigin("oracle", "b", 0, 171000))
            e.bits(bits("pifmrds_b.bits"))
            e.endOfInput()
        }
        assertEquals('B', station(events, "OK").value.groupVersion)
        assertEquals(6, events.filterIsInstance<RdsEvent.Status>().last().validGroups)
    }

    @Test
    fun lockedBoundaryIgnoresOverlappingA() {
        val events = mutableListOf<RdsEvent>()
        RdsBitstreamEngine(events::add).use { e ->
            e.start(MpxOrigin("oracle", "boundary", 0, 171000))
            e.bits(bits("pifmrds_boundary.bits"))
            e.status("check")
            assertEquals(3, events.filterIsInstance<RdsEvent.Status>().last().validGroups)
            val last = events.filterIsInstance<RdsEvent.Station>().last().value
            assertEquals("NEXT", last.radioText)
            assertFalse(last.radioTextComplete)
            assertEquals(1, last.textAb)
        }
    }

    @Test
    fun singleBitErrorsAreRejectedAndCleanGroupsReacquire() {
        val clean = bits("pifmrds_b.bits").copyOfRange(0, 104)
        for (position in clean.indices) {
            val events = mutableListOf<RdsEvent>()
            RdsBitstreamEngine(events::add).use { e ->
                e.start(MpxOrigin("oracle", "corrupt", 0, 171000))
                val corrupt = clean.copyOf()
                corrupt[position] = (corrupt[position].toInt() xor 1).toByte()
                e.bits(corrupt)
                assertTrue(events.none { it is RdsEvent.Station }, "bit $position")
                // Deliberately repeat: rolling acquisition can be inside a false A candidate.
                repeat(3) { e.bits(bits("pifmrds_b.bits")) }
                station(events, "OK")
            }
        }
    }

    @Test
    fun swappedLegacyOffsetsAreNotAccepted() {
        val stream = bits("pifmrds_b.bits")
        // Change valid C' and D checkwords to the invalid legacy mapping.
        for (g in 0 until stream.size / 104) for (block in 2..3) for (b in 0..9) {
            if (((0x350 xor 0x1B4) ushr (9 - b)) and 1 != 0) {
                val at = g * 104 + block * 26 + 16 + b
                stream[at] = (stream[at].toInt() xor 1).toByte()
            }
        }
        val events = mutableListOf<RdsEvent>()
        RdsBitstreamEngine(events::add).use { e ->
            e.start(MpxOrigin("oracle", "legacy", 0, 171000))
            e.bits(stream)
        }
        assertTrue(events.none { it is RdsEvent.Station })
    }

    @Test
    fun truncatedAndMisorderedGroupsAreRejected() {
        val group = bits("pifmrds_b.bits").copyOfRange(0, 104)
        val malformed =
            (0 until 104).map { group.copyOf(it) } +
                listOf(
                    group.copyOfRange(0, 52) +
                        group.copyOfRange(78, 104) +
                        group.copyOfRange(52, 78)
                )
        for (input in malformed) {
            val events = mutableListOf<RdsEvent>()
            RdsBitstreamEngine(events::add).use { e ->
                e.start(MpxOrigin("oracle", "partial", 0, 171000))
                e.bits(input)
                e.endOfInput()
            }
            assertTrue(events.none { it is RdsEvent.Station })
            assertFalse(events.filterIsInstance<RdsEvent.Status>().last().locked)
        }
    }

    private fun runMpx(rate: Int, noisy: Boolean, chunk: Int, origin: Long): List<RdsEvent> {
        val bytes = resource("pifmrds_${rate}_${if(noisy) "noisy" else "clean"}.wav")
        // Bounded fixture-only canonical PCM16 WAV; do not reuse generic audio import.
        require(
            bytes.size in 44..6_000_044 &&
                String(bytes, 0, 4) == "RIFF" &&
                String(bytes, 36, 4) == "data"
        )
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(
            buffer.getInt(24) == rate &&
                buffer.getShort(22).toInt() == 1 &&
                buffer.getShort(34).toInt() == 16
        )
        val samples = FloatArray((bytes.size - 44) / 2) { buffer.getShort(44 + it * 2) / 32768f }
        val events = mutableListOf<RdsEvent>()
        val d = if (rate == 171000) RdsMpxDecoder { e, _ -> events.add(e) } else null
        val p = if (rate == 256000) RdsMpxPipeline(events::add) else null
        d?.start(MpxOrigin("oracle", "mpx", origin, rate))
        p?.start("oracle", "mpx", origin)
        var i = 0
        while (i < samples.size) {
            val n = minOf(chunk, samples.size - i)
            val block = samples.copyOfRange(i, i + n)
            d?.accept(block, origin + i)
            p?.accept(block, origin + i)
            i += n
        }
        d?.endOfInput()
        p?.endOfInput()
        d?.close()
        p?.close()
        val found = station(events, "INDEPENDENT RDS")
        val tick =
            if (rate == 256000) found.provenance.sourceSampleIndex
            else found.provenance.recoveredMpxSample
        assertNotNull(tick)
        assertTrue(tick in origin until origin + samples.size)
        println(
            "PiFmRds rate=$rate noisy=$noisy chunk=$chunk groups=" +
                events.filterIsInstance<RdsEvent.Status>().last().validGroups
        )
        return events
    }

    @Test
    fun independentShapedMpxAt171k() {
        runMpx(171000, false, 1717, 0)
    }

    @Test
    fun independentShapedMpxAt256k() {
        runMpx(256000, false, 4096, 1234000)
    }

    @Test
    fun independentWeakNoisyClockOffsetMpx() {
        runMpx(256000, true, 1717, 0)
    }

    @Test
    fun independentChunksAndNonzeroOrigin() {
        assertEquals(runMpx(171000, false, 137, 80000), runMpx(171000, false, 2048, 80000))
    }
}
