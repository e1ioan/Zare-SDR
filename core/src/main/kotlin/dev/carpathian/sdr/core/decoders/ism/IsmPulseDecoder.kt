package dev.carpathian.sdr.core.decoders.ism

/**
 * Independent bounded pulse parsers. Durations in microseconds, not samples. Low gaps terminate
 * complete packets; finish() never invents a missing gap.
 */
internal class IsmPulseDecoder(private val emit: (IsmReading, Long) -> Unit) {
    private class Rows {
        val rows = ArrayList<IsmBits>()
        val bits = ArrayList<Boolean>()
        var broken = false

        fun bit(v: Boolean) {
            if (bits.size == 112) {
                bits.clear()
                broken = true
            }
            if (!broken) bits.add(v)
        }

        fun row() {
            if (!broken && bits.isNotEmpty()) {
                if (rows.size == 32) rows.clear()
                val b = ByteArray((bits.size + 7) / 8)
                for (i in bits.indices) if (bits[i])
                    b[i / 8] = (b[i / 8].toInt() or (128 ushr (i % 8))).toByte()
                rows.add(IsmBits(b, bits.size))
            }
            bits.clear()
            broken = false
        }

        fun bad() {
            bits.clear()
            broken = true
        }

        fun clear() {
            rows.clear()
            bits.clear()
            broken = false
        }
    }

    private val ppm = Rows()
    private val fine = Rows()
    private val bresser = Rows()
    private val auriol = Rows()
    private val extra = IsmExtraPulses(emit)
    private var auriolConsumed = false
    private var auriolDone = false
    private var fineConsumed = false
    private var ppmConsumed = false
    private var bresserConsumed = false
    private var ppmDone = false
    private var bresserDone = false

    fun lowStarted() {
        extra.lowStarted()
        auriolConsumed = false
        auriolDone = false
        fineConsumed = false
        ppmConsumed = false
        bresserConsumed = false
        ppmDone = false
        bresserDone = false
    }

    fun low(high: Double, gap: Double, tick: Long, rising: Boolean = false) {
        extra.low(high, gap, tick, rising)
        if (!auriolConsumed && (rising || gap >= 5000)) {
            auriolConsumed = true
            when {
                gap >= 5000 -> auriol.row()
                high !in 200.0..950.0 -> auriol.bad()
                gap in 1500.0..2650.0 -> auriol.bit(false)
                gap in 3500.0..4700.0 -> auriol.bit(true)
                else -> auriol.bad()
            }
        }
        if (!auriolDone && gap >= 9500) {
            auriolDone = true
            auriol.row()
            val candidates =
                listOf(IsmFamily.AURIOL_VAUNO, IsmFamily.TFA_TWIN_PLUS, IsmFamily.ACURITE_606)
                    .flatMap { IsmProtocol.decode(it, auriol.rows) }
            for (r in
                candidates.ifEmpty { IsmProtocol.decode(IsmFamily.PROLOGUE, auriol.rows) }) emit(
                r,
                tick,
            )
            auriol.clear()
        }
        if (!fineConsumed && (rising || gap >= 1250)) {
            fineConsumed = true
            when (high) {
                in 300.0..800.0 -> fine.bit(true)
                in 1100.0..1900.0 -> fine.bit(false)
                else -> fine.clear()
            }
            if (gap >= 1200) {
                fine.row()
                for (r in IsmProtocol.decode(IsmFamily.WH1080, fine.rows)) emit(r, tick)
                for (r in IsmProtocol.decode(IsmFamily.WH1050, fine.rows)) emit(r, tick)
                publish(fine, IsmFamily.FINE_OFFSET, tick)
            }
        }
        if (!ppmConsumed && (rising || gap >= 3100)) {
            ppmConsumed = true
            if (gap >= 3000) ppm.row()
            else if (high !in 100.0..850.0) ppm.bad()
            else
                when (gap) {
                    in 650.0..1400.0 -> ppm.bit(false)
                    in 1550.0..2600.0 -> ppm.bit(true)
                    in 3000.0..Double.MAX_VALUE -> ppm.row()
                    else -> ppm.bad()
                }
        }
        if (!ppmDone && gap >= 5500) {
            ppmDone = true
            ppm.row()
            publish(ppm, IsmFamily.RUBICSON, tick)
            publish(ppm, IsmFamily.NEXUS, tick)
        }
        if (!bresserConsumed && (rising || gap >= 650)) {
            bresserConsumed = true
            when (high) {
                in 150.0..350.0 -> bresser.bit(false)
                in 375.0..625.0 -> bresser.bit(true)
                in 650.0..900.0 -> bresser.row()
                else -> bresser.bad()
            }
            if (gap >= 625) bresser.row()
        }
        if (!bresserDone && gap >= 1300) {
            bresserDone = true
            bresser.row()
            publish(bresser, IsmFamily.BRESSER_3CH, tick)
        }
    }

    private fun publish(rows: Rows, family: IsmFamily, tick: Long) {
        for (r in IsmProtocol.decode(family, rows.rows)) emit(r, tick)
        // Rubicson and Nexus share the same physical rows; try both then clear.
        if (family != IsmFamily.RUBICSON) rows.clear()
    }
}
