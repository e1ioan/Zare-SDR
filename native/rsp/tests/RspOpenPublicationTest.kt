// SPDX-License-Identifier: GPL-3.0-or-later
package dev.carpathian.sdr

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import dev.carpathian.sdr.core.BorrowedIqBlock
import dev.carpathian.sdr.core.RadioConfig
import dev.carpathian.sdr.core.SampleFormat
import dev.carpathian.sdr.core.SdrSource
import dev.carpathian.sdr.core.formatIqRate
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class RspOpenPublicationTest {
    @Test
    fun normalRadioSessionPublishesFirmwareCapabilitiesBeforeItsFirstIqBlock() {
        val name = System.getenv("ZARE_RSP_MOCK_MODEL")
        val pid =
            when (name) {
                "RSP1A" -> 0x3000
                "RSP1B" -> 0x3050
                else -> error("Missing mock model")
            }
        val text = String::class.java
        val int = Integer.TYPE
        val device =
            UsbDevice::class
                .java
                .getConstructor(text, int, int, int, int, int, text, text, text, text)
                .newInstance("1", 0x1df7, pid, 0, 0, 0, null, null, "3.01", null)
        val app = RuntimeEnvironment.getApplication()
        val bus = shadowOf(app.getSystemService(UsbManager::class.java))
        bus.addOrUpdateUsbDevice(device, true)
        try {
            for ((rate, bits) in
                listOf(
                    2_000_000 to 14,
                    2_048_000 to 12,
                    5_120_000 to 14,
                    6_144_000 to 12,
                    8_192_000 to 10,
                )) {
                val source = RspSource(app, device)
                val initial = source.capabilities
                val config = RadioConfig(1_090_000_000L, rate)
                var ready = false
                var delivered = false
                source.stream(
                    config,
                    object : SdrSource.Listener {
                        override fun onReady(description: String) {
                            assertFalse(ready)
                            assertNotSame(initial, source.capabilities)
                            assertEquals(initial.qualifiedModes, source.capabilities.qualifiedModes)
                            assertEquals(name, source.capabilities.name)
                            assertTrue(description.contains("${formatIqRate(rate)} · $bits-bit"))
                            ready = true
                        }

                        override fun onBlock(block: BorrowedIqBlock) {
                            assertTrue(ready)
                            assertEquals(SampleFormat.CS16_LE, block.format)
                            assertTrue(
                                block.complexCount in
                                    1..source.capabilities.maxComplexSamplesPerBlock
                            )
                            assertNotNull(block.discontinuity)
                            delivered = true
                            source.close()
                        }

                        override fun onIq(interleavedU8: ByteArray, count: Int) =
                            error("Unexpected CU8")
                    },
                )
                assertTrue(delivered)
                val final = source.diagnostics()
                assertTrue(final.contains("adcHz=$rate deliveredHz=$rate"))
                assertTrue(final.contains("processCpuMs="))
                assertTrue(final.contains("atReadyDroppedComplex="))
                assertEquals(final, source.diagnostics())
            }
        } finally {
            bus.removeUsbDevice(device)
        }
    }
}
