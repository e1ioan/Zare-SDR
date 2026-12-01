package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.adsb.AdsbEvent
import java.io.File
import kotlin.math.roundToInt

/** Generated channel cases exercise the new recovery through each normalized input. */
internal fun interpolationPoolCases(
    pooled: (ByteArray, Int, Boolean) -> List<AdsbEvent.Frame>,
    normalized: (FloatArray, Int) -> List<AdsbEvent.Frame>,
) {
    val fixtures = File("core/src/test/resources/decoders/adsb/interpolation")
    fun cs16(samples: FloatArray) =
        ByteArray(samples.size * 2).also { out ->
            for (i in samples.indices) {
                val code = (samples[i] * 32768).roundToInt().coerceIn(-32768, 32767)
                out[2 * i] = code.toByte()
                out[2 * i + 1] = (code shr 8).toByte()
            }
        }
    for (rate in listOf(2000000, 2048000)) {
        for (bad in listOf(false, true)) {
            val bytes =
                fixtures.resolve("${if (bad) "bad-crc" else "smeared"}-$rate.cu8").readBytes()
            val samples = FloatArray(bytes.size) { (bytes[it].toUByte().toInt() - 127.5f) / 127.5f }
            val cu8 = pooled(bytes, rate, false)
            val full = normalized(samples, rate)
            val signed = pooled(cs16(samples), rate, true)
            val expected = if (bad) 0 else 16
            check(cu8.size == expected && full.size == expected && signed.size == expected)
            fun payloads(frames: List<AdsbEvent.Frame>) = frames.map { it.decoded.frame.hex }
            check(payloads(cu8) == payloads(full) && payloads(cu8) == payloads(signed))
            check(
                cu8.map { it.preambleSample to it.observedSample } ==
                    full.map { it.preambleSample to it.observedSample }
            )
            println("PASS interpolation rate=$rate badCrc=$bad CU8/CS16/CF32 frames=$expected")
        }
    }
}
