package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class AmSettingsTest {
    @Test
    fun ssbModeIdsAndFilterMetadata() {
        for (mode in listOf(DemodMode.USB, DemodMode.LSB)) {
            val settings = ReceiverSettings(mode = mode, ssbBandwidthHz = 2400)
            assertEquals(2400, settings.nativeBandwidth)
            assertEquals(2400, settings.bandwidthHz)
        }
        assertEquals(3, DemodMode.USB.nativeId)
        assertEquals(4, DemodMode.LSB.nativeId)
        assertFailsWith<IllegalArgumentException> { ReceiverSettings(ssbBandwidthHz = 100) }
    }

    @Test
    fun amSettingsAreCarriedInOrderAndDoNotChangeNfmDefaults() {
        val am =
            ReceiverSettings(
                mode = DemodMode.AM,
                amBandwidthHz = 6000,
                amAgc = false,
                squelchEnabled = true,
                squelchDbfs = -40,
            )
        assertEquals(2, am.mode.nativeId)
        assertEquals(6000, am.bandwidthHz)
        assertEquals(6000, am.nativeBandwidth)
        assertEquals(-40f, am.nativeSquelch)
        val q = IqQueue(2, 8)
        assertTrue(q.offer(byteArrayOf(1, 0), 2, receiver = am))
        assertTrue(q.offer(byteArrayOf(2, 0), 2, receiver = ReceiverSettings(DemodMode.NFM)))
        val a = q.take(1)!!
        assertEquals(am, a.receiver)
        q.release(a)
        val b = q.take(1)!!
        assertEquals(12500, b.receiver.bandwidthHz)
        assertTrue(b.receiver.amAgc)
        q.release(b)
        assertFailsWith<IllegalArgumentException> { ReceiverSettings(amBandwidthHz = 8000) }
    }

    @Test
    fun amTestSourceProducesAmplitudeModulationInsteadOfFm() {
        val source = TestToneSource(amplitudeModulation = true)
        var bytes = ByteArray(0)
        source.stream(
            RadioConfig(),
            object : SdrSource.Listener {
                override fun onReady(description: String) {
                    assertTrue(description.contains("AM"))
                }

                override fun onIq(interleavedU8: ByteArray, count: Int) {
                    bytes = interleavedU8.copyOf(count)
                    source.close()
                }
            },
        )
        assertEquals(32768, bytes.size)
        val inPhase = (bytes.indices step 2).map { bytes[it].toInt() and 255 }
        assertTrue(inPhase.max() - inPhase.min() in 58..62)
        for (i in 1 until bytes.size step 2) assertEquals(128, bytes[i].toInt() and 255)
    }
}
