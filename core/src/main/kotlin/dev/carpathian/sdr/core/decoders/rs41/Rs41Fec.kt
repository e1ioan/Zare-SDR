package dev.carpathian.sdr.core.decoders.rs41

/**
 * Original GF(256)/RS(255,231) decoder. Coefficients are low degree first, primitive polynomial
 * 0x11d, alpha=2, generator roots alpha^0..alpha^23. Berlekamp-Massey + Chien search + bounded GF
 * Gaussian magnitude solve. Rejects nonzero shortened padding, >12 errors and residual syndromes.
 */
internal object Rs41Fec {
    private val exp = IntArray(510)
    private val log = IntArray(256)

    init {
        var a = 1
        for (i in 0..254) {
            exp[i] = a
            log[a] = i
            a = a shl 1
            if (a and 256 != 0) a = a xor 0x11d
        }
        for (i in 255..509) exp[i] = exp[i - 255]
    }

    private fun mul(a: Int, b: Int) = if (a == 0 || b == 0) 0 else exp[log[a] + log[b]]

    private fun div(a: Int, b: Int): Int {
        require(b != 0)
        return if (a == 0) 0 else exp[Math.floorMod(log[a] - log[b], 255)]
    }

    private fun evaluate(c: IntArray, x: Int): Int {
        var y = 0
        for (i in c.indices.reversed()) y = mul(y, x) xor c[i]
        return y
    }

    private fun syndrome(c: IntArray) = IntArray(24) { evaluate(c, exp[it]) }

    private fun correct(c: IntArray, used: Int): IntArray? {
        val s = syndrome(c)
        if (s.all { it == 0 }) return IntArray(0)
        var locator = IntArray(25).also { it[0] = 1 }
        var old = locator.copyOf()
        var length = 0
        var distance = 1
        var previous = 1
        for (n in 0..23) {
            var d = s[n]
            for (i in 1..length) d = d xor mul(locator[i], s[n - i])
            if (d == 0) {
                distance++
                continue
            }
            val copy = locator.copyOf()
            val factor = div(d, previous)
            for (i in 0 until 25 - distance) locator[i + distance] =
                locator[i + distance] xor mul(factor, old[i])
            if (2 * length <= n) {
                length = n + 1 - length
                old = copy
                previous = d
                distance = 1
            } else distance++
        }
        if (length !in 1..12) return null
        val positions = (0..254).filter { evaluate(locator, exp[Math.floorMod(-it, 255)]) == 0 }
        if (positions.size != length || positions.any { it >= used }) return null
        val matrix =
            Array(length) { r ->
                IntArray(length + 1) { k ->
                    if (k == length) s[r] else exp[(r * positions[k]) % 255]
                }
            }
        for (col in 0 until length) {
            val row = (col until length).firstOrNull { matrix[it][col] != 0 } ?: return null
            val tmp = matrix[col]
            matrix[col] = matrix[row]
            matrix[row] = tmp
            val pivot = matrix[col][col]
            for (k in col..length) matrix[col][k] = div(matrix[col][k], pivot)
            for (r in 0 until length) if (r != col) {
                val v = matrix[r][col]
                for (k in col..length) matrix[r][k] = matrix[r][k] xor mul(v, matrix[col][k])
            }
        }
        for (i in positions.indices) c[positions[i]] = c[positions[i]] xor matrix[i][length]
        return if (syndrome(c).all { it == 0 }) positions.toIntArray() else null
    }

    data class Result(val bytes: ByteArray, val correctedPositions: List<Int>)

    fun decode(bytes: ByteArray): Result? {
        require(bytes.size == 320 || bytes.size == 518)
        val out = bytes.copyOf()
        val changes = ArrayList<Int>()
        val data = (bytes.size - 56) / 2
        for (channel in 0..1) {
            val c = IntArray(255)
            for (i in 0..23) c[i] = bytes[8 + channel * 24 + i].toInt() and 255
            for (i in 0 until data) c[i + 24] = bytes[56 + 2 * i + channel].toInt() and 255
            val positions = correct(c, 24 + data) ?: return null
            for (p in positions) {
                val at = if (p < 24) 8 + channel * 24 + p else 56 + 2 * (p - 24) + channel
                out[at] = c[p].toByte()
                changes.add(at)
            }
        }
        return Result(out, changes.sorted())
    }
}
