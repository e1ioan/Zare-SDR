package dev.carpathian.sdr.core.decoders.ais

import java.io.File
import kotlin.test.*

class AisRecoveryTest {
    private val root = File("src/test/resources/decoders/ais/recovery")
    private val source = AisIqSource("recovery", "one", 1024000, 162000000)

    private fun bytes() = root.resolve("weak-offset.cu8").readBytes()

    private fun fingerprint(messages: List<AisEvent.Message>) =
        messages.map {
            listOf(
                it.channel,
                it.observedSample,
                it.signalSampleTwice,
                AisTestData.hex(it.message.copyWire()),
            )
        }

    private fun feed(
        engine: AisIqEngine,
        data: ByteArray,
        chunk: Int = 16384,
        origin: Long = 0,
    ): List<AisEvent.Message> {
        val result = mutableListOf<AisEvent.Message>()
        var at = 0
        while (at < data.size / 2) {
            val n = minOf(chunk, data.size / 2 - at)
            result +=
                engine
                    .process(data.copyOfRange(at * 2, (at + n) * 2), n, origin + at, source)
                    .filterIsInstance<AisEvent.Message>()
            at += n
        }
        return result
    }

    @Test
    fun weakOffsetGmskRecoversAllGeneratedFramesWithStableBlockAndSourceClocks() {
        fun decode(chunk: Int, origin: Long = 0) =
            AisIqEngine().use { engine ->
                val result =
                    feed(engine, bytes(), chunk, origin) +
                        engine.finishRecovery().filterIsInstance<AisEvent.Message>()
                engine.finish()
                result
            }
        val ordinary = decode(16384)
        val expected =
            root.resolve("expected.tsv").readLines().map { it.replace('\t', ':') }.sorted()
        assertEquals(
            expected,
            ordinary.map { "${it.channel.nmea}:${AisTestData.hex(it.message.copyWire())}" }.sorted(),
        )
        assertEquals(fingerprint(ordinary), fingerprint(decode(127)))
        val origin = (1L shl 40) + 511
        val shifted = decode(701, origin)
        assertEquals(
            fingerprint(ordinary),
            fingerprint(
                shifted.map {
                    it.copy(
                        observedSample = it.observedSample - origin,
                        signalSampleTwice = it.signalSampleTwice - 2 * origin,
                    )
                }
            ),
        )
        assertTrue(
            ordinary.all {
                it.signalSampleTwice >= 0 && it.signalSampleTwice <= 2 * it.observedSample
            }
        )
    }

    @Test
    fun finiteEofDrainsACompleteBurstOnceWithoutAppendingSourceSamples() {
        val data = bytes().copyOf(322944 * 2)
        AisIqEngine().use { engine ->
            val before = feed(engine, data)
            val tail = engine.finishRecovery().filterIsInstance<AisEvent.Message>()
            assertEquals(3, before.size)
            assertEquals(1, tail.size)
            assertTrue(tail.single().observedSample < 322944)
            assertTrue(tail.single().signalSampleTwice < 2 * 322944)
            assertTrue(engine.finishRecovery().isEmpty())
            assertEquals(322944L, engine.finish().nextSample)
        }
    }

    @Test
    fun cancellationAndRetuneDoNotPublishThePendingBurst() {
        val data = bytes().copyOf(322944 * 2)
        AisIqEngine().use { engine ->
            assertEquals(3, feed(engine, data).size)
            engine.close() // Cancellation is not finite EOF.
        }
        AisIqEngine().use { engine ->
            assertEquals(3, feed(engine, data).size)
            engine.reset("retune")
            assertTrue(engine.finishRecovery().isEmpty())
            assertNull(engine.finish().nextSample)
        }
    }

    @Test
    fun corruptedCrcAndIncompleteBurstsNeverBecomeRecoveredMessages() {
        for (data in listOf(root.resolve("bad-crc.cu8").readBytes(), bytes().copyOf(65000 * 2))) {
            AisIqEngine().use { engine ->
                assertTrue(feed(engine, data).isEmpty())
                assertTrue(engine.finishRecovery().isEmpty())
                engine.finish()
            }
        }
    }

    @Test
    fun transferChecksIntegrityBoundsAndOutputOverflow() {
        val empty = ByteArray(AisRecoveryTransfer.BYTES)
        assertTrue(AisRecoveryTransfer.messages(empty, source, 0, 100).isEmpty())
        assertFailsWith<IllegalArgumentException> {
            AisRecoveryTransfer.messages(empty.copyOf(1), source, 0, 100)
        }
        assertFailsWith<IllegalArgumentException> {
            AisRecoveryTransfer.messages(empty.copyOf().also { it[0] = 9 }, source, 0, 100)
        }
        assertFailsWith<IllegalStateException> {
            AisRecoveryTransfer.messages(empty.copyOf().also { it[1] = 1 }, source, 0, 100)
        }
    }
}
