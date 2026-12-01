package dev.carpathian.sdr.core.decoders.ism

/**
 * Additional OOK physical formats. Each lane owns a finite burst buffer and runs on sparse edges
 * only. Reset of the outer IQ parser discards all lanes.
 */
internal class IsmExtraPulses(private val emit: (IsmReading, Long) -> Unit) {
    private class Burst(private val limit: Int = 112) {
        private val bits = ByteArray((limit + 7) / 8)
        private var count = 0
        private var invalid = false
        val rows = ArrayList<IsmBits>()

        fun bit(one: Boolean) {
            if (invalid) return
            if (count == limit) {
                bad()
                return
            }
            if (one) bits[count / 8] = (bits[count / 8].toInt() or (128 ushr (count % 8))).toByte()
            count++
        }

        fun bad() {
            invalid = true
        }

        fun row() {
            if (!invalid && count > 0) {
                if (rows.size == 32) rows.clear()
                rows.add(IsmBits(bits.copyOf((count + 7) / 8), count))
            }
            clearRow()
        }

        fun clearRow() {
            bits.fill(0)
            count = 0
            invalid = false
        }

        fun clear() {
            rows.clear()
            clearRow()
        }
    }

    // Most PPM models send identical rows separated by long gaps. A gap crossing
    // closes a row once; a later crossing closes the burst. No fabricated last gap.
    private inner class Ppm(
        val family: IsmFamily,
        val highs: ClosedFloatingPointRange<Double>,
        val short: ClosedFloatingPointRange<Double>,
        val long: ClosedFloatingPointRange<Double>,
        val boundary: Double,
        val end: Double,
    ) {
        val burst = Burst()
        var consumed = false
        var done = false
        var framed = false
        var bridgedHigh = 0.0

        fun lowStarted() {
            consumed = false
            done = false
        }

        fun low(h: Double, g: Double, tick: Long, rising: Boolean) {
            if (!consumed && (rising || g >= boundary)) {
                consumed = true
                // Older GT-WT02 signals can contain very brief envelope dropouts
                // inside their ~800 us highs. Bridge only observed sub-80 us lows,
                // far shorter than any valid data gap; enforce the final high width.
                if (family == IsmFamily.GT_WT02 && rising && g <= 80) {
                    bridgedHigh = (bridgedHigh + h + g).coerceAtMost(2000.0)
                    return
                }
                val high = h + bridgedHigh
                bridgedHigh = 0.0
                when {
                    g >= boundary -> {
                        burst.row()
                        framed = true
                        if (family == IsmFamily.GT_WT02 && burst.rows.size >= 2) {
                            val r = IsmProtocol.decode(family, burst.rows)
                            if (r.isNotEmpty()) {
                                for (item in r) emit(item, tick)
                                burst.clear()
                            }
                        }
                    }
                    high !in highs -> burst.bad()
                    g in short -> burst.bit(false)
                    g in long -> burst.bit(true)
                    else -> burst.bad()
                }
            }
            if (!done && g >= end) {
                done = true
                burst.row()
                if (framed) publish(burst, family, tick) else burst.clear()
                framed = false
                bridgedHigh = 0.0
            }
        }
    }

    private val ppm =
        arrayOf(
            Ppm(
                IsmFamily.AURIOL_AFW2A1,
                200.0..850.0,
                350.0..1100.0,
                1150.0..2200.0,
                2400.0,
                4000.0,
            ),
            Ppm(
                IsmFamily.AURIOL_AFT77B2,
                250.0..790.0,
                300.0..690.0,
                710.0..1100.0,
                1150.0,
                2400.0,
            ),
            Ppm(IsmFamily.GT_WT02, 200.0..1200.0, 1500.0..3400.0, 3500.0..6900.0, 7500.0, 15000.0),
        )

    // 986 uses a long sync train. The final separator is not a data symbol;
    // accept only forty actually observed gaps and their full CRC.
    private val fridge = Burst(40)
    private var fridgeSync = 0
    private var fridgeBits = 0
    private var fridgeConsumed = false

    private fun fridgeLow(h: Double, g: Double, tick: Long, rising: Boolean) {
        if (fridgeConsumed || !rising && g < 2400) return
        fridgeConsumed = true
        if (h in 1300.0..1900.0 && g in 1250.0..1900.0) {
            if (fridgeBits != 0) fridge.clear()
            fridgeBits = 0
            fridgeSync = (fridgeSync + 1).coerceAtMost(4)
            return
        }
        if (fridgeSync >= 3 && h in 120.0..400.0 && (g in 360.0..690.0 || g in 720.0..1160.0)) {
            fridge.bit(g >= 720)
            if (++fridgeBits == 40) {
                fridge.row()
                publish(fridge, IsmFamily.ACURITE_986, tick)
                fridgeBits = 0
                fridgeSync = 0
            }
        } else {
            fridgeSync = 0
            fridgeBits = 0
            fridge.clear()
        }
    }

    private inner class Pwm(
        val short: ClosedFloatingPointRange<Double>,
        val long: ClosedFloatingPointRange<Double>,
        val sync: ClosedFloatingPointRange<Double>,
        val syncGap: ClosedFloatingPointRange<Double>,
        val period: ClosedFloatingPointRange<Double>,
        val requiredSync: Int,
        val end: Double,
        val families: Array<IsmFamily>,
    ) {
        val burst = Burst()
        var preamble = 0
        var collecting = false
        var consumed = false

        fun lowStarted() {
            consumed = false
        }

        fun low(h: Double, g: Double, tick: Long, rising: Boolean) {
            if (consumed || !rising && g < end) return
            consumed = true
            if (h in sync && g in syncGap) {
                if (collecting) {
                    burst.row()
                    collecting = false
                    preamble = 0
                }
                if (preamble < 16) preamble++
                return
            }
            if (preamble >= requiredSync) collecting = true
            preamble = 0
            if (collecting) {
                val terminal =
                    g >= end || (families.first() == IsmFamily.LACROSSE_TX141 && g >= 900)
                when {
                    !terminal && h + g !in period -> burst.bad()
                    h in short -> burst.bit(false)
                    h in long -> burst.bit(true)
                    else -> burst.bad()
                }
            }
            if (g >= end) {
                if (collecting) burst.row()
                // The shared 250/625 us PWM format has distinct 40/41-bit payloads.
                if (burst.rows.isNotEmpty())
                    for (f in families) for (r in IsmProtocol.decode(f, burst.rows)) emit(r, tick)
                burst.clear()
                collecting = false
                preamble = 0
            }
        }
    }

    private val pwm =
        arrayOf(
            Pwm(
                140.0..310.0,
                340.0..560.0,
                690.0..1080.0,
                550.0..1100.0,
                460.0..860.0,
                3,
                1700.0,
                arrayOf(IsmFamily.LACROSSE_TX141),
            ),
            Pwm(
                175.0..345.0,
                500.0..720.0,
                740.0..1030.0,
                350.0..1200.0,
                620.0..1150.0,
                2,
                1700.0,
                arrayOf(IsmFamily.AURIOL_HG02832, IsmFamily.GT_WT03),
            ),
            Pwm(
                145.0..300.0,
                320.0..510.0,
                530.0..745.0,
                430.0..800.0,
                460.0..775.0,
                3,
                1700.0,
                arrayOf(IsmFamily.ACURITE_TOWER),
            ),
        )

    private val oregon = IsmOregonPulses(emit)

    fun lowStarted() {
        for (p in ppm) p.lowStarted()
        for (p in pwm) p.lowStarted()
        fridgeConsumed = false
        oregon.lowStarted()
    }

    fun low(high: Double, gap: Double, tick: Long, rising: Boolean) {
        for (p in ppm) p.low(high, gap, tick, rising)
        for (p in pwm) p.low(high, gap, tick, rising)
        fridgeLow(high, gap, tick, rising)
        oregon.low(high, gap, tick, rising)
    }

    private fun publish(burst: Burst, family: IsmFamily, tick: Long) {
        if (burst.rows.isNotEmpty()) for (r in IsmProtocol.decode(family, burst.rows)) emit(r, tick)
        burst.clear()
    }
}
