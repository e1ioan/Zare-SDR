package dev.carpathian.sdr.core.signalid

/**
 * ITU-R M.584-2. Two exact batch sync words 544 bits apart, with a valid complete BCH(31,21) + even
 * parity codeword after each sync, same phase, clock and polarity. Checks framing only. No paging
 * addresses or message text are returned.
 */
internal class PocsagSync(private val found: (Int, Long, Long) -> Unit) {
    private class Slicer(val rate: Int, var phase: Int) {
        var accumulator = 0.0
        var word = 0
        var bits = 0
        var checkAt = -1
        var inverted = false
        var syncTick = 0L
        val priorBit = IntArray(2) { -10000 }
        val priorTick = LongArray(2)
    }

    private val paths =
        listOf(512, 1200, 2400).flatMap { rate -> List(4) { Slicer(rate, it * 16000) } }
    private var published = -100000L

    private fun valid(word: Int): Boolean {
        if (Integer.bitCount(word) % 2 != 0) return false
        var check = word ushr 1
        for (k in 30 downTo 10) if (check and (1 shl k) != 0) check = check xor (0x769 shl (k - 10))
        return check == 0
    }

    fun push(hz: Double, tick: Long) {
        for (s in paths) {
            s.accumulator += hz
            s.phase += s.rate
            if (s.phase < 64000) continue
            s.phase -= 64000
            s.word = (s.word shl 1) or (if (s.accumulator < 0) 1 else 0)
            s.accumulator = 0.0
            s.bits++
            if (s.bits == s.checkAt && valid(if (s.inverted) s.word.inv() else s.word)) {
                val p = if (s.inverted) 1 else 0
                if (s.bits - s.priorBit[p] == 544 && s.syncTick - published > 2000) {
                    found(s.rate, s.priorTick[p], s.syncTick)
                    published = s.syncTick
                }
                s.priorBit[p] = s.bits
                s.priorTick[p] = s.syncTick
            }
            if (s.bits >= 32 && (s.word == 0x7cd215d8 || s.word.inv() == 0x7cd215d8)) {
                s.inverted = s.word != 0x7cd215d8
                s.checkAt = s.bits + 32
                s.syncTick = tick
            }
        }
    }
}
