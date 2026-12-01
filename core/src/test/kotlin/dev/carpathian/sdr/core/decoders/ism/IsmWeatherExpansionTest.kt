package dev.carpathian.sdr.core.decoders.ism

import dev.carpathian.sdr.core.decoders.IqClock
import kotlin.test.*
import org.junit.Test

class IsmWeatherExpansionTest {
    private fun bits(hex: String, n: Int) =
        IsmBits(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), n)

    private data class Vector(
        val family: IsmFamily,
        val bits: IsmBits,
        val count: Int,
        val model: String,
        val id: Int,
        val temperature: Double?,
        val humidity: Int?,
        val integrity: IsmIntegrity,
    )

    // Wire rows extracted from the independent recordings, plus the published
    // TX141TH test row and a complete generated negative refrigerator vector.
    private val vectors =
        listOf(
            Vector(
                IsmFamily.PROLOGUE,
                bits("52580C7380", 36),
                4,
                "Prologue-TH",
                37,
                19.9,
                56,
                IsmIntegrity.REPEATED_NO_CHECKSUM,
            ),
            Vector(
                IsmFamily.TFA_TWIN_PLUS,
                bits("E40F702BE0", 36),
                2,
                "TFA-TwinPlus",
                7,
                23.9,
                56,
                IsmIntegrity.CHECKSUM,
            ),
            Vector(
                IsmFamily.TFA_TWIN_PLUS,
                bits("E44C1F73F0", 36),
                2,
                "TFA-TwinPlus",
                7,
                -12.5,
                50,
                IsmIntegrity.CHECKSUM,
            ),
            Vector(
                IsmFamily.AURIOL_AFW2A1,
                bits("908FF8A520", 36),
                10,
                "Auriol-AFW2A1",
                144,
                -0.8,
                82,
                IsmIntegrity.REPEATED_NO_CHECKSUM,
            ),
            Vector(
                IsmFamily.AURIOL_HG02832,
                bits("2254009D06", 40),
                1,
                "Auriol-HG02832",
                34,
                15.7,
                84,
                IsmIntegrity.CHECKSUM,
            ),
            Vector(
                IsmFamily.AURIOL_AFT77B2,
                bits("A5C2B020201008C370", 68),
                1,
                "Auriol-AFT77B2",
                43,
                20.1,
                null,
                IsmIntegrity.CHECKSUM,
            ),
            Vector(
                IsmFamily.GT_WT02,
                bits("3400DE7778", 37),
                2,
                "GT-WT02",
                52,
                22.2,
                59,
                IsmIntegrity.CHECKSUM,
            ),
            Vector(
                IsmFamily.GT_WT02,
                bits("9B44409DC8", 39),
                2,
                "GT-WT02",
                109,
                25.8,
                59,
                IsmIntegrity.CHECKSUM,
            ),
            Vector(
                IsmFamily.GT_WT03,
                bits("30460FF29B00", 41),
                1,
                "GT-WT03",
                48,
                -1.4,
                70,
                IsmIntegrity.CHECKSUM,
            ),
            Vector(
                IsmFamily.LACROSSE_TX141,
                bits("7592BD1CC0", 37),
                3,
                "LaCrosse-TX141Bv2",
                117,
                20.1,
                null,
                IsmIntegrity.REPEATED_NO_CHECKSUM,
            ),
            Vector(
                IsmFamily.LACROSSE_TX141,
                bits("2192BFC900", 33),
                3,
                "LaCrosse-TX141Bv3",
                33,
                20.3,
                null,
                IsmIntegrity.REPEATED_NO_CHECKSUM,
            ),
            Vector(
                IsmFamily.LACROSSE_TX141,
                bits("E7112C0A9E00", 41),
                1,
                "LaCrosse-TX141THBv2",
                231,
                -20.0,
                10,
                IsmIntegrity.CHECKSUM,
            ),
            Vector(
                IsmFamily.LACROSSE_TX141,
                bits("095641012370514800", 65),
                2,
                "LaCrosse-TX141W",
                87617,
                6.7,
                81,
                IsmIntegrity.CRC8,
            ),
            Vector(
                IsmFamily.ACURITE_606,
                bits("A38065EA", 32),
                3,
                "Acurite-606TX",
                163,
                10.1,
                null,
                IsmIntegrity.CHECKSUM,
            ),
            Vector(
                IsmFamily.ACURITE_TOWER,
                bits("2F1544CA09F34E", 56),
                1,
                "Acurite-Tower",
                12053,
                26.7,
                74,
                IsmIntegrity.CHECKSUM,
            ),
            Vector(
                IsmFamily.ACURITE_986,
                bits("CC42BE008B", 40),
                1,
                "Acurite-986",
                17021,
                19.0 * 5 / 9,
                null,
                IsmIntegrity.CRC8,
            ),
            Vector(
                IsmFamily.ACURITE_986,
                bits("A1083540C7", 40),
                1,
                "Acurite-986",
                4268,
                -37.0 * 5 / 9,
                null,
                IsmIntegrity.CRC8,
            ),
            Vector(
                IsmFamily.WH1080,
                bits("FFA051DA52000212650E02", 88),
                1,
                "Fineoffset-WHx080",
                5,
                7.4,
                82,
                IsmIntegrity.CRC8,
            ),
            Vector(
                IsmFamily.WH1050,
                bits("FEB203BA7A04060415F2", 79),
                1,
                "Fineoffset-WH1050",
                144,
                7.7,
                61,
                IsmIntegrity.CRC8,
            ),
        )

    @Test
    fun independentWeatherVectors() {
        for (v in vectors) {
            val r = IsmProtocol.decode(v.family, List(v.count) { v.bits }).single()
            assertEquals(v.model, r.model)
            assertEquals(v.id, r.deviceId)
            assertEquals(v.temperature!!, r.temperatureCelsius!!, 1e-8)
            assertEquals(v.humidity, r.humidityPercent)
            assertEquals(v.integrity, r.integrity)
        }
    }

    @Test
    fun integrityBytesAndRepeatGates() {
        for (v in vectors) {
            if (v.count > 1)
                assertTrue(
                    IsmProtocol.decode(v.family, List(v.count - 1) { v.bits }).isEmpty(),
                    v.model,
                )
            if (v.integrity == IsmIntegrity.REPEATED_NO_CHECKSUM) continue
            // Change a bit within the integrity field, not unused trailing bits.
            val bit =
                when (v.family) {
                    IsmFamily.LACROSSE_TX141 -> if (v.bits.bitCount >= 64) 56 else 32
                    IsmFamily.GT_WT03 -> 32
                    else -> v.bits.bitCount - 1
                }
            val b = v.bits.copyBytes()
            b[bit / 8] = (b[bit / 8].toInt() xor (128 ushr (bit % 8))).toByte()
            assertTrue(
                IsmProtocol.decode(v.family, List(v.count) { IsmBits(b, v.bits.bitCount) })
                    .isEmpty(),
                v.model,
            )
        }
        val pro = vectors.first()
        assertTrue(
            IsmProtocol.decode(pro.family, listOf(bits("FF", 8)) + List(7) { pro.bits }).isEmpty()
        )
        // Never supply an inferred CRC bit for a 39-bit fridge frame.
        assertTrue(
            IsmProtocol.decode(IsmFamily.ACURITE_986, listOf(bits("A1083540C6", 39))).isEmpty()
        )
    }

    @Test
    fun oregonManchesterAndRainMeasurements() {
        fun decode(hex: String, count: Int): IsmReading {
            val w = bits(hex, count)
            val levels = ArrayList<Boolean>()
            for (i in 0 until count) {
                val b = w.bits(i, 1) != 0
                levels.add(b)
                levels.add(!b)
            }
            val runs = ArrayList<Pair<Boolean, Int>>()
            for (l in levels) {
                if (runs.isNotEmpty() && runs.last().first == l)
                    runs[runs.lastIndex] = l to runs.last().second + 1
                else runs.add(l to 1)
            }
            val readings = ArrayList<IsmReading>()
            val p = IsmOregonPulses { r, _ -> readings.add(r) }
            var tick = 0L
            var index = if (runs.first().first) 0 else 1
            while (index < runs.size) {
                val high = runs[index].second * 488.0
                val gap = if (index + 2 >= runs.size) 4000.0 else runs[index + 1].second * 488.0
                p.lowStarted()
                p.low(high, gap, tick++, true)
                index += 2
            }
            return readings.single()
        }
        val pcr = decode("000000549820C20A4806A2C482C0", 108)
        assertEquals("Oregon-PCR800", pcr.model)
        assertNull(pcr.temperatureCelsius)
        assertEquals(123.456 * 25.4, pcr.rainTotalMm!!, 1e-8)
        assertEquals(1.25 * 25.4, pcr.rainRateMmPerHour!!, 1e-8)
        val rgr = decode("55555555999A656AAAAA5AA6AA9A6A5A66A65A9A6AA59AAAAA", 200)
        assertEquals("Oregon-RGR968", rgr.model)
        assertEquals(1234.5, rgr.rainTotalMm)
        assertEquals(12.3, rgr.rainRateMmPerHour)
    }

    @Test
    fun windOnlyReadingsPreserveIndependentFieldAgeAndBand() {
        val c = IqClock("receiver", "first", 1024000, 868300000)
        val t =
            IsmProtocol.decode(IsmFamily.LACROSSE_TX141, List(2) { bits("095641012370514800", 65) })
                .single()
        val w =
            IsmProtocol.decode(IsmFamily.LACROSSE_TX141, List(2) { bits("09564102029000D200", 65) })
                .single()
        assertNull(w.temperatureCelsius)
        assertEquals(4.1 / 3.6, w.windAverageMps!!, 1e-8)
        val table = IsmSensorTable()
        table.accept(IsmEvent.Reading(c, 100, 200, t))
        val s = table.accept(IsmEvent.Reading(c, 200, 400, w))!!
        assertEquals(100L, s.temperatureCelsius!!.sample)
        assertEquals(200L, s.windAverageMps!!.sample)
        assertEquals(1, s.history.size)
        table.accept(
            IsmEvent.Reading(c.copy(segmentId = "next", hardwareCenterHz = 433920000), 100, 200, w)
        )
        assertEquals(2, table.snapshot().size)
        val other = table.snapshot().last()
        assertNull(other.temperatureCelsius)
        assertTrue(other.history.isEmpty())
    }

    @Test
    fun narrowBandAdmissionMatchesActualRatePolicy() {
        for (hz in listOf(433050000L, 433920000, 434790000, 863000000, 868300000, 870000000)) {
            assertTrue(IsmIqEngine.accepts(1024000, hz))
            assertTrue(IsmIqEngine.acceptsPool(2000000, hz))
            assertTrue(IsmIqEngine.acceptsPool(5120000, hz))
            assertFalse(IsmIqEngine.acceptsPool(250000, hz))
        }
        for (hz in listOf(433049999L, 434790001, 862999999, 870000001, 915000000)) assertFalse(
            IsmIqEngine.acceptsPool(1024000, hz)
        )
    }
}
