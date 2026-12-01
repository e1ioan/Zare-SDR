package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class UsbIdentificationAccessTest {
    @Test
    fun probeRefusesASecondOwnerAndBlocksNewReceiverSources() {
        assertTrue(UsbIdentificationAccess.begin())
        try {
            assertFalse(UsbIdentificationAccess.begin())
            assertTrue(UsbIdentificationAccess.ready())
            var closed = false
            val source =
                object : SdrSource {
                    override val capabilities =
                        Capabilities(name = "Test", sampleRates = setOf(1_024_000, 2_048_000))

                    override fun stream(config: RadioConfig, listener: SdrSource.Listener) =
                        error("Must not start while identification owns USB")

                    override fun close() {
                        closed = true
                    }

                    override fun tune(frequencyHz: Long) = error("Must not tune")
                }
            try {
                RadioService.start(RuntimeEnvironment.getApplication(), source, RadioConfig(), true)
                fail("Receiver started during identification")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message.orEmpty().contains("Close USB identification"))
            }
            assertTrue(closed)
            assertFalse(RadioService.radio.state.value.running)
        } finally {
            UsbIdentificationAccess.end()
        }
        assertFalse(UsbIdentificationAccess.active())
        assertTrue(UsbIdentificationAccess.begin())
        UsbIdentificationAccess.end()
    }

    @Test
    fun queuedReceiverStartIsClosedBeforeIdentificationBecomesReady() {
        var closed = false
        val source =
            object : SdrSource {
                override val capabilities =
                    Capabilities(name = "Pending test", sampleRates = setOf(1_024_000, 2_048_000))

                override fun stream(config: RadioConfig, listener: SdrSource.Listener) =
                    error("Must not stream")

                override fun tune(frequencyHz: Long) = error("Must not tune")

                override fun close() {
                    closed = true
                }
            }
        RadioService.start(RuntimeEnvironment.getApplication(), source, RadioConfig(), true)
        assertFalse(closed)
        assertTrue(UsbIdentificationAccess.begin())
        try {
            assertTrue(closed)
            assertTrue(UsbIdentificationAccess.ready())
            // A delayed service start after the pending request was cancelled stays stopped.
            val service =
                org.robolectric.Robolectric.buildService(RadioService::class.java).create()
            try {
                service.get().onStartCommand(null, 0, 1)
                assertFalse(RadioService.radio.state.value.running)
            } finally {
                service.destroy()
            }
        } finally {
            UsbIdentificationAccess.end()
        }
    }
}
