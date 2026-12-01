package dev.carpathian.sdr.core.decoders.ism

import dev.carpathian.sdr.core.decoders.IqClock
import kotlin.test.*
import org.junit.Test

class IsmFskTest {
    private fun String.hexBytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val clock = IqClock("synthetic", "0", 2000000, 868300000)
    private val wh51 = "5100C4F26F7F00F819FFFFFF9A9D".hexBytes()
    private val bresser6 = "5EAA188002C318FA8FFB2768118481FFF072".hexBytes()

    private fun bits(bytes: ByteArray): BooleanArray =
        BooleanArray(bytes.size * 8) { i -> bytes[i / 8].toInt() and (1 shl (7 - i % 8)) != 0 }

    private fun soft(bits: BooleanArray, samplesPerBit: Int, invert: Boolean = false): ShortArray =
        ShortArray(bits.size * samplesPerBit) {
            if (bits[it / samplesPerBit] xor invert) 7500 else -6000
        }

    private fun weatherSamples(invert: Boolean = false, body: ByteArray = wh51): ShortArray =
        soft(
            bits(ByteArray(4) { 0xaa.toByte() } + byteArrayOf(0x2d, 0xd4.toByte()) + body),
            29,
            invert,
        )

    @Test
    fun weatherBothPolaritiesAndIntegrity() {
        for (invert in listOf(false, true)) {
            val d = IsmFskBurstDemod(500000)
            weatherSamples(invert).forEach { assertTrue(d.push(it).isEmpty()) }
            val r = d.push(IsmFskBatch.IDLE).single()
            assertEquals("Fineoffset-WH51", r.model)
            assertEquals(0, r.soilMoisturePercent)
            assertEquals(1.5, r.batteryVolts)
            assertEquals(IsmIntegrity.CRC8, r.integrity)
            assertContentEquals(wh51, r.bits.copyBytes())
            assertTrue(d.finishObserved().isEmpty())
        }
        val damaged = wh51.copyOf().also { it[6] = 1 }
        val d = IsmFskBurstDemod(500000)
        weatherSamples(body = damaged).forEach { d.push(it) }
        assertTrue(d.finishObserved().isEmpty())
        weatherSamples().dropLast(29).forEach { d.push(it) }
        assertTrue(d.finishObserved().isEmpty())
    }

    // Fictional CRC-correct C/T link frames are negative controls, never transmitted.
    private fun crcBlock(data: ByteArray): ByteArray {
        var c = 0
        for (b in data) {
            c = c xor ((b.toInt() and 255) shl 8)
            repeat(8) { c = ((c shl 1) xor if (c and 0x8000 != 0) 0x3d65 else 0) and 65535 }
        }
        c = c xor 65535
        return data + byteArrayOf((c ushr 8).toByte(), c.toByte())
    }

    private fun meterSamples(mode: String, invert: Boolean = false): ShortArray {
        val symbols = intArrayOf(22, 13, 14, 11, 28, 25, 26, 19, 44, 37, 38, 35, 52, 49, 50, 41)
        val out = ArrayList<Boolean>()
        fun append(value: Int, width: Int) {
            for (i in width - 1 downTo 0) out.add(value and (1 shl i) != 0)
        }
        repeat(6) { append(0xaa, 8) }
        append(0x543d, 16)
        val header = "19444304785634120107".hexBytes()
        val body = ByteArray(16) { it.toByte() }
        val frame =
            if (mode == "B") {
                append(0x543d, 16)
                crcBlock(header.copyOf().also { it[0] = 27 } + body)
            } else {
                if (mode == "C") append(0x54cd, 16)
                crcBlock(header) + crcBlock(body)
            }
        for (b in frame) {
            val v = b.toInt() and 255
            if (mode != "T") append(v, 8)
            else {
                append(symbols[v ushr 4], 6)
                append(symbols[v and 15], 6)
            }
        }
        return soft(out.toBooleanArray(), 5, invert)
    }

    @Test
    fun validWirelessMbusNeverReportsAtGateOrEof() {
        assertContentEquals(
            "313233343536373839C2B7".hexBytes(),
            crcBlock("123456789".encodeToByteArray()),
        )
        for (mode in listOf("C", "T", "B")) for (invert in listOf(false, true)) {
            val d = IsmFskBurstDemod(500000)
            val samples = meterSamples(mode, invert)
            repeat(4) {
                samples.forEach { assertTrue(d.push(it).isEmpty()) }
                assertTrue(d.push(IsmFskBatch.IDLE).isEmpty())
            }
            samples.forEach { assertTrue(d.push(it).isEmpty()) }
            assertTrue(d.finishObserved().isEmpty())
            // Ignoring a meter burst must not disable the next useful sensor.
            weatherSamples().forEach { d.push(it) }
            assertEquals("Fineoffset-WH51", d.finishObserved().single().model)
        }
    }

    private fun batch(soft: ShortArray, from: Int, count: Int): IsmFskBatch {
        val b = IsmFskBatch()
        b.meta[0] = 1
        b.meta[1] = count
        b.meta[2] = 3
        b.meta[3] = 4
        b.centers[0] = clock.hardwareCenterHz
        soft.copyInto(b.values, 0, from, from + count)
        return b
    }

    @Test
    fun meterNoEventsOrSensorStateEvenAtNaturalEof() {
        for (mode in listOf("C", "T", "B")) {
            val samples = meterSamples(mode)
            val pulses = IsmPulseBatch()
            IsmIqEngine().use { e ->
                val events =
                    e.processPulses(
                        pulses,
                        samples.size * 4,
                        0,
                        clock,
                        batch(samples, 0, samples.size),
                    )
                assertIs<IsmEvent.Gap>(events.single())
                assertEquals(IsmEvent.End(clock, samples.size * 4L), e.finish().single())
            }
        }
    }

    @Test
    fun weatherNaturalEofAndAtomicMetadataRejection() {
        val samples = weatherSamples()
        val split = 2000
        val pulses = IsmPulseBatch()
        IsmIqEngine().use { e ->
            assertIs<IsmEvent.Gap>(
                e.processPulses(pulses, split * 4, 0, clock, batch(samples, 0, split)).single()
            )
            val next = batch(samples, split, samples.size - split)
            next.meta[0] = 2
            next.centers[1] = 868950000
            assertFailsWith<IllegalArgumentException> {
                e.processPulses(pulses, (samples.size - split) * 4, split * 4L, clock, next)
            }
            next.meta[0] = 1
            next.centers[1] = 0
            next.meta[2] = 2
            assertFailsWith<IllegalArgumentException> {
                e.processPulses(pulses, (samples.size - split) * 4, split * 4L, clock, next)
            }
            next.meta[2] = 3
            assertTrue(
                e.processPulses(pulses, (samples.size - split) * 4, split * 4L, clock, next)
                    .isEmpty()
            )
            val tail = e.finish()
            val r = assertIs<IsmEvent.Reading>(tail.first())
            assertEquals(clock.hardwareCenterHz, r.reading.channelCenterHz)
            assertEquals(samples.size * 4L - 1, r.observedSample)
            assertEquals(2 * r.observedSample - 64, r.signalSampleTwice)
            assertEquals(IsmEvent.End(clock, samples.size * 4L), tail.last())
            assertEquals(2, tail.size)
        }
        IsmIqEngine().use { e ->
            e.processPulses(pulses, split * 4, 0, clock, batch(samples, 0, split))
            e.processPulses(
                pulses,
                (samples.size - split) * 4,
                split * 4L + 4,
                clock,
                batch(samples, split, samples.size - split),
            )
            assertIs<IsmEvent.End>(e.finish().single())
        }
    }

    @Test
    fun boundedCarrierWindow() {
        val d = IsmFskBurstDemod(500000)
        repeat(65537) { d.push(7500) }
        assertTrue(d.finishObserved().isEmpty())
        assertEquals(1L, d.discardedLong)
        weatherSamples().forEach { d.push(it) }
        assertEquals(1, d.finishObserved().size)
    }

    @Test
    fun sensorDisplayFilterUsesExactSharedIdentityWithoutChangingHistory() {
        val r = assertNotNull(IsmFskWeatherProtocols.bresser6(bresser6))
        val first = IsmEvent.Reading(clock, 1000, 1936, r)
        // A short ID alone is not enough to identify a weather sensor.
        val second = first.copy(observedSample = 2000, reading = r.copy(sensorType = 4))
        val table = IsmSensorTable()
        assertEquals(first.sensorKey(), table.accept(first)?.key)
        assertEquals(second.sensorKey(), table.accept(second)?.key)
        assertNotEquals(first.sensorKey(), second.sensorKey())
        val selected = first.sensorKey()
        for ((mode, expected) in
            listOf(
                IsmSensorFilterMode.ALL to 2,
                IsmSensorFilterMode.ONLY to 1,
                IsmSensorFilterMode.EXCLUDE to 1,
            )) {
            val sensors = table.snapshot().filter { mode.matches(selected, it.key) }
            val packets = listOf(first, second).filter { mode.matches(selected, it.sensorKey()) }
            assertEquals(expected, sensors.size)
            assertEquals(sensors.map { it.key }, packets.map { it.sensorKey() })
            assertEquals(2, table.snapshot().size)
        }
        table.accept(first.copy(observedSample = 3000))
        assertEquals(2L, table.snapshot().first { it.key == selected }.observations)
    }
}
