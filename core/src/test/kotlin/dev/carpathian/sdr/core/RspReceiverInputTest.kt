package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class RspReceiverInputTest {
    private class Source(val blocks: List<BorrowedIqBlock>) : SdrSource {
        var closed = 0
        override val capabilities =
            Capabilities(
                "RSP",
                SampleFormat.CS16_LE,
                setOf(2000000),
                87500000L..108000000L,
                maxComplexSamplesPerBlock = 4032,
            )

        override fun stream(config: RadioConfig, listener: SdrSource.Listener) {
            listener.onReady("RSP")
            blocks.forEach(listener::onBlock)
        }

        override fun tune(frequencyHz: Long) {}

        override fun close() {
            closed++
        }
    }

    private val config = RadioConfig(100000000, 2000000)

    private fun listener(accept: (BorrowedIqBlock) -> Unit = {}) =
        object : AcquisitionSession.Listener {
            override fun onReady(description: String) {}

            override fun onBlock(block: BorrowedIqBlock) = accept(block)
        }

    @Test
    fun legacyConsumerStillRejectsCs16() {
        assertFailsWith<IllegalArgumentException> {
            AcquisitionSession(Source(emptyList()), config)
        }
        assertFailsWith<IllegalArgumentException> {
            ReceiverInput.CU8.validate(config, SampleFormat.CS16_LE)
        }
    }

    @Test
    fun poolInputPreservesSignedBytesAndComplexClock() {
        val bytes = byteArrayOf(0, -128, -1, 127)
        val source =
            Source(
                listOf(
                    BorrowedIqBlock(bytes, 4, SampleFormat.CS16_LE, 100, "start"),
                    BorrowedIqBlock(bytes, 4, SampleFormat.CS16_LE, 105, "gap"),
                )
            )
        val seen = mutableListOf<Long>()
        AcquisitionSession(source, config, ReceiverInput.WP1_CS16)
            .stream(
                listener {
                    assertSame(bytes, it.bytes)
                    seen.add(it.firstComplexSample)
                }
            )
        assertEquals(listOf(100L, 105L), seen)
        assertEquals(1, source.closed)
    }

    @Test
    fun badFormatSizeAndUnmarkedGapFailClosed() {
        for (block in
            listOf(
                BorrowedIqBlock(ByteArray(4), 4, SampleFormat.CU8, 0),
                BorrowedIqBlock(ByteArray(4033 * 4), 4033 * 4, SampleFormat.CS16_LE, 0),
                BorrowedIqBlock(ByteArray(4), 4, SampleFormat.CS16_LE, 2),
            )) {
            val source = Source(listOf(block))
            assertFailsWith<IllegalArgumentException> {
                AcquisitionSession(source, config, ReceiverInput.WP1_CS16).stream(listener())
            }
            assertEquals(1, source.closed)
        }
    }

    @Test
    fun noPackedTwelveBitOrRtlGainFallback() {
        for (c in
            listOf(
                config.copy(sampleRate = 2048000),
                config.copy(frequencyHz = 145000000),
                config.copy(gainIndex = 14),
            )) assertFailsWith<IllegalArgumentException> {
            AcquisitionSession(Source(emptyList()), c, ReceiverInput.WP1_CS16)
        }
    }
}
