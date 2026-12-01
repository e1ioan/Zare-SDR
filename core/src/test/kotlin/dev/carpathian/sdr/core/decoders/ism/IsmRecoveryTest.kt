package dev.carpathian.sdr.core.decoders.ism

import dev.carpathian.sdr.core.decoders.IqClock
import kotlin.test.*
import org.junit.Test

class IsmRecoveryTest {
    private fun bits(hex: String, count: Int = 42) =
        IsmBits(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), count)

    private val ahfl = bits("f200ef7c4140")
    private val vauno = bits("af0fa27c01c0")

    private fun read(wire: IsmBits, repeats: Int) =
        IsmProtocol.decode(IsmFamily.AURIOL_VAUNO, List(repeats) { wire })

    @Test
    fun independentAuriolAndVaunoVectors() {
        // Both checked with the pinned rtl_433 -y oracle (183/230).
        val a = read(ahfl, 2).single()
        assertEquals(242, a.deviceId)
        assertEquals(1, a.channel)
        assertEquals(23.9, checkNotNull(a.temperatureCelsius), 1e-9)
        assertEquals(62, a.humidityPercent)
        assertNull(a.batteryOk) // The same wire matches both models with conflicting battery bits.
        assertNull(a.testButton)
        assertEquals(IsmIntegrity.CHECKSUM, a.integrity)
        val v = read(vauno, 4).single()
        assertEquals(175, v.deviceId)
        assertEquals(-9.4, checkNotNull(v.temperatureCelsius), 1e-9)
        assertEquals(62, v.humidityPercent)
        assertEquals(true, v.batteryOk)
        assertTrue(read(ahfl, 1).isEmpty())
        assertTrue(read(vauno, 3).isEmpty())
    }

    @Test
    fun corruptOrTruncatedFramesAndMixedRepeatsAreNotAccepted() {
        for (wire in listOf(ahfl, vauno)) {
            for (bit in 0 until 42) {
                val changed = wire.copyBytes()
                changed[bit / 8] = (changed[bit / 8].toInt() xor (128 ushr (bit % 8))).toByte()
                assertTrue(read(IsmBits(changed, 42), 4).isEmpty(), "bit $bit")
            }
        }
        assertTrue(read(bits("f200ef7c40", 40), 5).isEmpty())
        assertTrue(
            IsmProtocol.decode(IsmFamily.AURIOL_VAUNO, listOf(ahfl, vauno, vauno, vauno)).isEmpty()
        )
    }

    @Test
    fun portableEnvelopeReceivesCenteredOokWithLargeIqBias() {
        val rate = 1024000
        // Synthetic constant-carrier OOK at exactly the tuned center. The quiet interval
        // estimates receiver DC. Off/on amplitude is smaller than the I/Q bias.
        val segments = ArrayList<Pair<Int, Boolean>>()
        fun low(us: Int) {
            segments.add(us to false)
        }
        fun high(us: Int) {
            segments.add(us to true)
        }
        low(500000)
        repeat(5) {
            for (bit in 0 until ahfl.bitCount) {
                high(580)
                low(if (ahfl.bits(bit, 1) == 0) 2060 else 4120)
            }
            high(580)
            low(9050)
        }
        low(100000)
        val pcm = ArrayList<ByteArray>()
        for ((us, on) in segments) {
            val n = (us.toLong() * rate / 1000000).toInt()
            val i = if (on) 162 else 158
            pcm.add(ByteArray(n * 2) { if (it % 2 == 0) i.toByte() else 149.toByte() })
        }
        val source = IqClock("synthetic", "one", rate, 433920000)
        fun replay(chunk: Int): List<IsmEvent.Reading> {
            val reports = ArrayList<IsmEvent.Reading>()
            IsmIqEngine().use { e ->
                var first = 0L
                for (data in pcm) {
                    var at = 0
                    while (at < data.size / 2) {
                        val count = minOf(chunk, data.size / 2 - at)
                        reports +=
                            e.process(
                                    data.copyOfRange(at * 2, (at + count) * 2),
                                    count,
                                    first,
                                    source,
                                )
                                .filterIsInstance<IsmEvent.Reading>()
                        at += count
                        first += count
                    }
                }
                assertEquals(first, (e.finish().single() as IsmEvent.End).nextSample)
            }
            return reports
        }
        val a = replay(16384).single()
        val b = replay(257).single()
        assertEquals(ahfl.hex, a.reading.bits.hex)
        assertEquals(a.reading.bits.hex, b.reading.bits.hex)
        assertEquals(a.observedSample, b.observedSample)
    }
}
