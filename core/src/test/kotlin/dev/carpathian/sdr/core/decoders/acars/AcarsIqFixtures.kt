package dev.carpathian.sdr.core.decoders.acars

import dev.carpathian.sdr.core.decoders.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/**
 * Independent upstream waveform placed on multiple synthetic RF carriers. Not a physical IQ
 * recording.
 */
object AcarsIqFixtures {
    private val root =
        File("src/test/resources/decoders/acars").let {
            if (it.exists()) it else File("core/src/test/resources/decoders/acars")
        }
    val audio: Array<FloatArray> by lazy {
        val b =
            ByteBuffer.wrap(File(root, "acarsdec-test.wav").readBytes())
                .order(ByteOrder.LITTLE_ENDIAN)
        b.position(12)
        while (true) {
            val tag = ByteArray(4)
            b.get(tag)
            val size = b.int
            if (String(tag, Charsets.US_ASCII) == "data") {
                val a = Array(4) { FloatArray(size / 8) }
                for (n in a[0].indices) for (c in 0..3) a[c][n] = b.short / 32768f
                return@lazy a
            }
            b.position(b.position() + size + (size and 1))
        }
        @Suppress("UNREACHABLE_CODE") emptyArray()
    }

    fun expected(channel: Int): List<String> =
        File(root, "oracle-expected.txt")
            .readLines()
            .filter { it.startsWith("$channel ") }
            .map { it.split(' ')[2] }
            .sorted()

    fun payload(report: AcarsIqReport): String {
        val raw = report.block.rawBytes
        return raw.copyOfRange(1, raw.size - 3).joinToString("") {
            "%02x".format(it.toInt() and 127)
        }
    }

    fun generate(
        plan: AcarsChannelPlan,
        rate: Int = plan.preferredRate,
        center: Long = plan.centerHz,
        mapping: List<Int> = plan.channelsHz.indices.map { it % 4 },
        dc: Double = 0.10,
        levels: List<Double> = plan.channelsHz.map { 1.0 },
        signed: Boolean = false,
    ): ByteArray {
        val compatible = if (signed) plan.acceptsPool(rate, center) else plan.accepts(rate, center)
        require(compatible && mapping.size == plan.channelsHz.size && levels.size == mapping.size)
        val count = audio[0].size.toLong() * rate / 12000
        val out = ByteArray((count * (if (signed) 4 else 2)).toInt())
        val nr = DoubleArray(mapping.size) { 1.0 }
        val ni = DoubleArray(mapping.size)
        val cs = DoubleArray(mapping.size) { cos(2 * PI * (plan.channelsHz[it] - center) / rate) }
        val sn = DoubleArray(mapping.size) { sin(2 * PI * (plan.channelsHz[it] - center) / rate) }
        val peaks =
            DoubleArray(mapping.size) { c ->
                audio[mapping[c]].maxOf { abs(it) }.toDouble().coerceAtLeast(1e-9)
            }
        val scale = 0.8 / levels.sum()
        for (n in 0 until count.toInt()) {
            val t = n * 12000.0 / rate
            val at = t.toInt()
            val fraction = t - at
            var r = dc
            var i = 0.0
            for (c in mapping.indices) {
                val a = audio[mapping[c]]
                val modulation = a[at] + (a[minOf(at + 1, a.lastIndex)] - a[at]) * fraction
                val envelope = levels[c] * scale * (0.5 + 0.35 * modulation / peaks[c])
                r += envelope * nr[c]
                i += envelope * ni[c]
                val x = nr[c] * cs[c] - ni[c] * sn[c]
                ni[c] = ni[c] * cs[c] + nr[c] * sn[c]
                nr[c] = x
                if (n % 4096 == 4095) {
                    val norm = hypot(nr[c], ni[c])
                    nr[c] /= norm
                    ni[c] /= norm
                }
            }
            require(abs(r) < 1 && abs(i) < 1) { "Fixture clips; reduce signal/DC levels" }
            if (signed) {
                val real = (r * 32768).roundToInt().coerceIn(-32768, 32767)
                val imag = (i * 32768).roundToInt().coerceIn(-32768, 32767)
                out[4 * n] = real.toByte()
                out[4 * n + 1] = (real shr 8).toByte()
                out[4 * n + 2] = imag.toByte()
                out[4 * n + 3] = (imag shr 8).toByte()
            } else {
                out[2 * n] = (r * 127.5 + 127.5).roundToInt().coerceIn(0, 255).toByte()
                out[2 * n + 1] = (i * 127.5 + 127.5).roundToInt().coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    fun decode(
        plan: AcarsChannelPlan,
        iq: ByteArray,
        rate: Int = plan.preferredRate,
        center: Long = plan.centerHz,
        chunk: Int = 16384,
        origin: Long = 0,
        utc: Long? = null,
    ): List<AcarsIqReport> {
        val e = AcarsIqEngine(plan)
        val clock = IqClock("external-waveform", "synthetic-rf", rate, center, utc)
        val out = ArrayList<PacketOutput>()
        var n = 0
        while (n < iq.size / 2) {
            val count = minOf(chunk, iq.size / 2 - n)
            out += e.process(iq.copyOfRange(n * 2, (n + count) * 2), count, origin + n, clock)
            n += count
        }
        out += e.finish()
        return out.filterIsInstance<PacketOutput.Data>().map { it.report as AcarsIqReport }
    }
}
