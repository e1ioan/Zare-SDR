package dev.carpathian.sdr.core.decoders.ism

/** Manchester edge recovery for Oregon v2.1 (double coded) and v3. */
internal class IsmOregonPulses(private val emit: (IsmReading, Long) -> Unit) {
    private val bits = BooleanArray(512)
    private var size = 0
    private var elapsed = 0.0
    private var broken = false
    private var consumed = false

    private fun bit(b: Boolean) {
        if (size == bits.size) broken = true
        if (!broken) bits[size++] = b
    }

    fun lowStarted() {
        consumed = false
    }

    fun low(high: Double, gap: Double, tick: Long, rising: Boolean) {
        if (consumed || !rising && gap < 2400) return
        consumed = true
        if (high !in 260.0..1150.0 || gap < 260 || gap in 1300.0..2399.999) {
            // An unrelated short edge ends the contiguous Manchester region.
            // Only complete checksum-bearing messages can survive this boundary.
            if (!broken) decode(tick)
            size = 0
            elapsed = 0.0
            broken = false
            return
        }
        if (size == 0) bit(false)
        elapsed += high
        if (elapsed > 660) {
            bit(true)
            elapsed = 0.0
        }
        if (gap >= 2400) {
            if (!broken) decode(tick)
            size = 0
            elapsed = 0.0
            broken = false
            return
        }
        elapsed += gap
        if (elapsed > 660) {
            bit(false)
            elapsed = 0.0
        }
    }

    private fun value(start: Int, n: Int): Int {
        var a = 0
        for (i in start until start + n) a = (a shl 1) or if (bits[i]) 1 else 0
        return a
    }

    private fun payload(data: BooleanArray, count: Int): IsmBits {
        val b = ByteArray((count + 7) / 8)
        // Oregon sends the bits of each nibble least-significant first.
        for (i in 0 until count) if (data[i]) {
            val j = (i / 4) * 4 + 3 - i % 4
            b[j / 8] = (b[j / 8].toInt() or (128 ushr (j % 8))).toByte()
        }
        return IsmBits(b, count)
    }

    private fun decode(tick: Long) {
        // v2.1 preamble alternates for at least 16 bits, then the double-coded
        // sync nibble appears as 10011001. Opposite-phase bit pairs are mandatory.
        for (p in 16..minOf(48, size - 8)) {
            if (value(p, 8) != 0x99 || (p - 15 until p).any { bits[it] == bits[it - 1] }) continue
            val data = BooleanArray(192)
            var n = 0
            var i = p + 8
            while (i + 1 < size && n < data.size && bits[i] != bits[i + 1]) {
                data[n++] = bits[i + 1]
                i += 2
            }
            if (n >= 56) {
                val w = payload(data, n / 4 * 4)
                val r = IsmOregonProtocol.decode(w, 2)
                if (r != null) {
                    emit(r, tick)
                    return
                }
            }
        }
        // v3 uses a zero (occasionally one) run and one sync nibble; a burst
        // can contain multiple complete copies. Bound each candidate to its model.
        for (p in 12..size - 4 - 56) {
            if (value(p, 4) != 5 || (p - 11 until p).any { bits[it] != bits[it - 1] }) continue
            val n = minOf(112, size - p - 4) / 4 * 4
            val data = BooleanArray(n) { bits[p + 4 + it] }
            val r = IsmOregonProtocol.decode(payload(data, n), 3)
            if (r != null) emit(r, tick)
        }
    }
}
