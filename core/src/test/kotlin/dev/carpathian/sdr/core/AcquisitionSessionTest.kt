package dev.carpathian.sdr.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.*
import org.junit.Test

class AcquisitionSessionTest {
    private class Backend(
        override val capabilities: Capabilities =
            Capabilities(
                "fake",
                frequencyRangeHz = 1_000L..2_200_000_000L,
                sampleRates = setOf(1_024_000, 2_048_000),
                canRetune = true,
                gain = GainCapabilities.Indexed(4),
            ),
        val body: (SdrSource.Listener) -> Unit,
    ) : SdrSource {
        val closes = AtomicInteger()
        val opens = AtomicInteger()
        var tuned: Long? = null
        var requestedGain: Int? = null

        override fun stream(config: RadioConfig, listener: SdrSource.Listener) {
            opens.incrementAndGet()
            body(listener)
        }

        override fun tune(frequencyHz: Long) {
            tuned = frequencyHz
        }

        override fun setGain(index: Int?) {
            requestedGain = index
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private fun listener(accept: (BorrowedIqBlock) -> Unit = {}) =
        object : AcquisitionSession.Listener {
            override fun onReady(description: String) {}

            override fun onBlock(block: BorrowedIqBlock) = accept(block)
        }

    private fun block(first: Long = 0, count: Int = 2, gap: String? = null) =
        BorrowedIqBlock(ByteArray(count * 2), count * 2, SampleFormat.CU8, first, gap)

    @Test
    fun deviceNeutralRequestsRetainFormatAndPrecisionWhileCurrentFrontendRejectsThem() {
        val request = RadioConfig(2_400_000_000, 6_000_000)
        val caps =
            Capabilities("future", SampleFormat.CS16_LE, setOf(6_000_000), 1L..6_000_000_000L)
        caps.validate(request)
        val bytes = byteArrayOf(0, 128.toByte(), 255.toByte(), 127)
        val input = BorrowedIqBlock(bytes, 4, SampleFormat.CS16_LE, 0)
        assertEquals(1, input.complexCount)
        assertContentEquals(bytes, input.ownedCopy().bytes)
        val backend = Backend(caps) { error("Must not open") }
        assertFailsWith<IllegalArgumentException> { AcquisitionSession(backend, request) }
        assertEquals(0, backend.opens.get())
        assertFailsWith<IllegalArgumentException> {
            BorrowedIqBlock(ByteArray(7), 7, SampleFormat.CF32_LE, 0)
        }
    }

    @Test
    fun qualifiedModesKeepRateAndFrequencyPairedAtStartAndRetune() {
        val first = RadioConfig(90_000_000, 1_024_000)
        val otherBand = 110_000_000L
        val fixed = DeviceControl.Fixed("test.fixed", "Fixed", "Off")
        val caps =
            Capabilities(
                "test",
                sampleRates = setOf(1_024_000, 2_048_000),
                frequencyRangeHz = 87_500_000L..120_000_000L,
                canRetune = true,
                modeOverrides =
                    listOf(
                        QualifiedMode("low", 87_500_000L..100_000_000L, 1_024_000, listOf(fixed)),
                        QualifiedMode("high", 110_000_000L..120_000_000L, 2_048_000),
                    ),
            )
        lateinit var session: AcquisitionSession
        val backend =
            Backend(caps) {
                it.onReady("ready")
                assertFailsWith<IllegalArgumentException> { session.tune(otherBand) }
                session.tune(95_000_000)
            }
        assertEquals(listOf(fixed), caps.controls(first))
        assertEquals(listOf(2_048_000), caps.sampleRatesAt(otherBand))
        assertFailsWith<IllegalArgumentException> {
            AcquisitionSession(backend, first.copy(frequencyHz = otherBand))
        }
        assertFailsWith<IllegalArgumentException> { backend.setControl(fixed.id, 1) }
        session = AcquisitionSession(backend, first)
        session.stream(listener())
        assertEquals(95_000_000L, backend.tuned)
    }

    @Test
    fun gainAndDeviceLimitsAreValidatedBeforeOpening() {
        val backend = Backend { error("Must not open") }
        for (c in
            listOf(
                RadioConfig(gainIndex = 4),
                RadioConfig(sampleRate = 2_400_000),
                RadioConfig(frequencyHz = backend.capabilities.frequencyRangeHz.first - 1),
            )) {
            assertFailsWith<IllegalArgumentException> { AcquisitionSession(backend, c) }
        }
        assertEquals(0, backend.opens.get())
        assertFailsWith<IllegalArgumentException> {
            DriverLaunch.uri(12345, RadioConfig(sampleRate = 1234))
        }
    }

    @Test
    fun borrowedStorageAndComplexIndicesSurviveCompatibilityBridgeWithoutCopy() {
        val bytes = ByteArray(8) { it.toByte() }
        val copies = mutableListOf<BorrowedIqBlock>()
        val starts = mutableListOf<Long>()
        val backend = Backend { l ->
            l.onReady("ready")
            l.onIq(bytes, 8)
            bytes[0] = 99
            l.onIq(bytes, 4)
        }
        val session = AcquisitionSession(backend, RadioConfig())
        session.stream(
            listener {
                assertSame(bytes, it.bytes)
                starts.add(it.firstComplexSample)
                copies.add(it.ownedCopy())
            }
        )
        assertEquals(listOf(0L, 4L), starts)
        assertEquals(0, copies[0].bytes[0].toInt())
        assertEquals(99, copies[1].bytes[0].toInt())
        assertEquals(1, backend.closes.get())
        assertEquals(AcquisitionSession.Phase.ENDED, session.phase)
        assertFailsWith<IllegalStateException> { session.stream(listener()) }
        session.close()
        session.close()
        assertEquals(1, backend.closes.get())
    }

    @Test
    fun markedGapsPreserveAbsoluteClockAndUnmarkedOrBackwardClocksFail() {
        val starts = mutableListOf<Long>()
        val good = Backend { l ->
            l.onReady("ready")
            l.onBlock(block())
            l.onBlock(block(10, gap = "USB input gap"))
            l.onBlock(block(12))
        }
        val session = AcquisitionSession(good, RadioConfig())
        session.stream(listener { starts.add(it.firstComplexSample) })
        assertEquals(1L, session.explicitDiscontinuities)
        assertEquals(listOf(0L, 10L, 12L), starts)
        for (bad in listOf(block(10), block(0, gap = "Cannot rewind"))) {
            val b = Backend { l ->
                l.onReady("ready")
                l.onBlock(block())
                l.onBlock(bad)
            }
            assertFailsWith<IllegalArgumentException> {
                AcquisitionSession(b, RadioConfig()).stream(listener())
            }
            assertEquals(1, b.closes.get())
        }
    }

    @Test
    fun malformedLegacyAndOversizeBlocksNeverReachConsumer() {
        for (send in
            listOf<(SdrSource.Listener) -> Unit>(
                { it.onIq(ByteArray(3), 3) },
                { it.onBlock(block(count = 16385)) },
            )) {
            var called = false
            val b = Backend { l ->
                l.onReady("ready")
                send(l)
            }
            val session = AcquisitionSession(b, RadioConfig())
            assertFailsWith<IllegalArgumentException> { session.stream(listener { called = true }) }
            assertEquals(1L, session.rejectedBlocks)
            assertFalse(called)
            assertEquals(1, b.closes.get())
        }
    }

    @Test
    fun earlyAndDuplicateCallbacksAreRejected() {
        for (send in
            listOf<(SdrSource.Listener) -> Unit>(
                { it.onBlock(block()) },
                {
                    it.onReady("one")
                    it.onReady("two")
                },
            )) {
            val b = Backend(body = send)
            assertFailsWith<IllegalStateException> {
                AcquisitionSession(b, RadioConfig()).stream(listener())
            }
        }
    }

    @Test
    fun commandsUseAcquisitionOwnerAndCancellationSuppressesLateCallbacks() {
        lateinit var session: AcquisitionSession
        var received = 0
        val b = Backend { l ->
            l.onReady("ready")
            session.tune(145_500_000)
            session.setGain(2)
            var wrongThread: Throwable? = null
            thread {
                    try {
                        session.tune(100_000_000)
                    } catch (t: Throwable) {
                        wrongThread = t
                    }
                }
                .join(1000)
            assertTrue(wrongThread is IllegalStateException)
            l.onBlock(block())
            session.close()
            l.onBlock(block(2))
            l.onReady("late")
        }
        session = AcquisitionSession(b, RadioConfig())
        session.stream(listener { received++ })
        assertEquals(1, received)
        assertEquals(145_500_000L, b.tuned)
        assertEquals(2, b.requestedGain)
        assertEquals(1, b.closes.get())
        assertEquals(AcquisitionSession.Phase.CLOSED, session.phase)
    }

    @Test
    fun closeBeforeStartAndConsumerFailureReleaseExactlyOnce() {
        val b = Backend { error("Must not open") }
        val s = AcquisitionSession(b, RadioConfig())
        s.close()
        assertFailsWith<IllegalStateException> { s.stream(listener()) }
        assertEquals(0, b.opens.get())
        assertEquals(1, b.closes.get())
        val failing = Backend { l ->
            l.onReady("ready")
            l.onBlock(block())
        }
        assertFailsWith<IllegalStateException> {
            AcquisitionSession(failing, RadioConfig()).stream(listener { error("consumer") })
        }
        assertEquals(1, failing.closes.get())
    }

    @Test
    fun anotherThreadCanCancelABlockedSourceWithoutWaitingForItsCallback() {
        val ready = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val source =
            object : SdrSource {
                override val capabilities =
                    Capabilities("blocking", sampleRates = setOf(1_024_000, 2_048_000))

                override fun stream(config: RadioConfig, listener: SdrSource.Listener) {
                    listener.onReady("ready")
                    ready.countDown()
                    check(cancelled.await(2, TimeUnit.SECONDS))
                }

                override fun tune(frequencyHz: Long) = Unit

                override fun close() {
                    cancelled.countDown()
                }
            }
        val session = AcquisitionSession(source, RadioConfig())
        thread {
            try {
                session.stream(listener())
            } finally {
                finished.countDown()
            }
        }
        assertTrue(ready.await(1, TimeUnit.SECONDS))
        session.close()
        assertTrue(finished.await(1, TimeUnit.SECONDS))
    }

    @Test
    fun legacyListenersRejectSignedAndFloatBlocksInsteadOfReinterpretingBytes() {
        val legacy =
            object : SdrSource.Listener {
                override fun onReady(description: String) = Unit

                override fun onIq(interleavedU8: ByteArray, count: Int) {
                    error("Must not reinterpret")
                }
            }
        for (format in listOf(SampleFormat.CS16_LE, SampleFormat.CF32_LE)) {
            assertFailsWith<IllegalArgumentException> {
                legacy.onBlock(BorrowedIqBlock(ByteArray(8), 8, format, 0))
            }
        }
    }

    @Test
    fun callbacksFromAnotherThreadAreRejectedWithoutPublishing() {
        var received = false
        val b = Backend { l ->
            l.onReady("ready")
            var failure: Throwable? = null
            thread {
                    try {
                        l.onBlock(block())
                    } catch (t: Throwable) {
                        failure = t
                    }
                }
                .join(1000)
            assertTrue(failure is IllegalStateException)
        }
        val session = AcquisitionSession(b, RadioConfig())
        session.stream(listener { received = true })
        assertFalse(received)
        assertEquals(1L, session.rejectedBlocks)
    }

    @Test
    fun replayUsesRecordedConfigurationAndExactTailClockWithoutGainControl() {
        val file = java.nio.file.Files.createTempFile("session", ".asdriq").toFile()
        try {
            val config = RadioConfig(97_400_000, 1_024_000, 17)
            val info = IqMetadata(config, 123456, 16387, false)
            val payload = ByteArray(16387 * 2) { (it * 31).toByte() }
            java.io.DataOutputStream(file.outputStream()).use {
                ReferenceIq.writeHeader(it, info)
                it.write(payload)
            }
            val source = ReplaySource(file)
            assertFalse(source.capabilities.canRetune)
            assertEquals(GainCapabilities.None, source.capabilities.gain)
            assertFailsWith<IllegalArgumentException> {
                AcquisitionSession(source, config.copy(gainIndex = 2))
            }
            val starts = mutableListOf<Long>()
            val bytes = java.io.ByteArrayOutputStream()
            AcquisitionSession(source, config)
                .stream(
                    listener {
                        starts.add(it.firstComplexSample)
                        bytes.write(it.bytes, 0, it.byteCount)
                    }
                )
            assertEquals(listOf(0L, 16384L), starts)
            assertContentEquals(payload, bytes.toByteArray())
        } finally {
            file.delete()
        }
    }
}
