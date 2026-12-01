package dev.carpathian.sdr.core.signalid

import kotlin.math.*

/**
 * ETSI TS 102 361-1 BS/MS voice/data sync. Only outer dibits occur in these words. Sample four
 * phases at 4800 symbols/s. Corroborate an exact word on the same phase and polarity at an integral
 * same-slot interval. Never interprets speech or keys.
 */
internal object DmrBurstProof {
    init {
        System.loadLibrary("sdr_dsp")
    }

    external fun check(dibits: ByteArray): Int
}

internal class DmrSync(
    private val matched: (Long) -> Unit,
    private val verified: (Long, Int) -> Unit,
) {
    private val words =
        longArrayOf(0xDFF57D75DF5DL, 0xD5D7F77FD757L, 0x755FD7DF75F7L, 0x7F7D5DD57DFDL)
    private val phase = IntArray(4) { it * 16000 }
    private val sum = DoubleArray(4)
    private val count = IntArray(4)
    private val history = Array(4) { DoubleArray(132) }
    private val head = IntArray(4)
    private val due = IntArray(4) { -1 }
    private val zero = DoubleArray(4)
    private val threshold = DoubleArray(4)
    private val invert = BooleanArray(4)
    private val dibits = ByteArray(132)
    private val signs = IntArray(4)
    private val sampled = IntArray(4)
    private val last = Array(4) { LongArray(8) { -1000000L } }
    private var published = -1000000L

    fun push(f: Double, tick: Long) {
        for (p in phase.indices) {
            sum[p] += f
            count[p]++
            phase[p] += 4800
            if (phase[p] < 64000) continue
            phase[p] -= 64000
            val v = sum[p] / count[p]
            sum[p] = 0.0
            count[p] = 0
            val h = history[p]
            h[head[p]] = v
            head[p] = (head[p] + 1) % 132
            sampled[p]++
            if (sampled[p] == due[p] && sampled[p] >= 132) {
                for (i in 0 until 132) {
                    val value = (h[(head[p] + i) % 132] - zero[p]) * (if (invert[p]) -1 else 1)
                    dibits[i] =
                        (when {
                                value > threshold[p] -> 1
                                value >= 0 -> 0
                                value > -threshold[p] -> 2
                                else -> 3
                            })
                            .toByte()
                }
                val type = DmrBurstProof.check(dibits)
                if (type != 0) verified(tick, type)
            }
            signs[p] = ((signs[p] shl 1) or (if (v < 0) 1 else 0)) and 0xffffff
            if (sampled[p] < 24) continue
            // Fast sign match, followed by a modulation-depth and scatter check on hits.
            val bits = signs[p]
            for (w in patterns.indices) if (
                bits == patterns[w] || bits == (patterns[w] xor 0xffffff)
            ) {
                var pos = 0.0
                var neg = 0.0
                var posCount = 0
                val sync = DoubleArray(24) { h[(head[p] + 108 + it) % 132] }
                for (x in sync) if (x > 0) {
                    pos += x
                    posCount++
                } else neg += x
                pos /= posCount
                neg /= 24 - posCount
                if (
                    pos - neg !in 2100.0..5600.0 ||
                        sync.count { min(abs(it - pos), abs(it - neg)) < (pos - neg) * .26 } < 20
                )
                    continue
                // Complementary voice/data words form one family. A simultaneous hit
                // on multiple slicing phases adds no evidence.
                val family = (w % 2) * 2 + (if (bits == patterns[w]) 0 else 1)
                due[p] = sampled[p] + 54
                zero[p] = (pos + neg) * .5
                threshold[p] = (pos - neg) / 3
                invert[p] = bits != patterns[w]
                val old = last[p][family]
                last[p][family] = tick
                val delta = tick - old
                val slots = (delta / 1920.0).roundToInt()
                if (slots in 1..12 && abs(delta - slots * 1920L) <= 18 && tick - published > 640) {
                    if (published < 0) matched(old)
                    matched(tick)
                    published = tick
                }
                break
            }
        }
    }

    private val patterns =
        IntArray(words.size) { n ->
            var x = 0
            for (i in 23 downTo 0) x = (x shl 1) or ((words[n] ushr (2 * i + 1)).toInt() and 1)
            x
        }
}
