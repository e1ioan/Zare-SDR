import dev.carpathian.sdr.core.decoders.rds.RdsMpxFrontend
import kotlin.math.*

fun main() {
    val bits = IntArray(400) { i -> ((i * 73 + i / 7 + 19) % 11) % 2 }
    val samples = FloatArray(bits.size * 144)
    var polarity = 1
    for (b in bits.indices) {
        if (bits[b] == 1) polarity = -polarity
        for (k in 0 until 144) {
            val phase = 2.0 * PI * 57000.0 * (b * 144 + k) / 171000.0
            val symbol = if (k < 72) polarity else -polarity
            samples[b * 144 + k] = (0.3 * symbol * cos(phase)).toFloat()
        }
    }
    val decoded = ArrayList<Int>()
    val frontend = RdsMpxFrontend { bit, _ -> decoded.add(bit) }
    var pos = 0
    while (pos < samples.size) {
        val end = min(samples.size, pos + 317)
        frontend.accept(samples.copyOfRange(pos, end), end - pos, 80000L + pos)
        pos = end
    }
    frontend.finish()
    val found =
        (0..bits.size - decoded.size).any { offset ->
            decoded.indices.all { decoded[it] == bits[offset + it] }
        }
    println(
        "recovered=${decoded.size} alignmentAttempts=${frontend.synchronizationAttempts} rejected=${frontend.rejectedWindows} exactMatch=$found"
    )
    check(found && decoded.size > 300)
    // Exercise arbitrary chunks, source clock origin, and moderately noisy MPX.
    val noisy = samples.copyOf()
    val rng = java.util.Random(12345)
    for (i in noisy.indices) noisy[i] += (rng.nextGaussian() * 0.06).toFloat()
    val noisyOut = ArrayList<Int>()
    val noisyFrontend = RdsMpxFrontend { bit, _ -> noisyOut.add(bit) }
    noisyFrontend.accept(noisy, firstSample = 170000L)
    noisyFrontend.finish()
    val cleanMatch =
        (0..bits.size - noisyOut.size).any { offset ->
            noisyOut.indices.all { noisyOut[it] == bits[offset + it] }
        }
    println("noisyRecovered=${noisyOut.size} exactMatch=$cleanMatch")
    check(cleanMatch && noisyOut.size > 300)
    val badFrontend = RdsMpxFrontend { _, _ -> }
    try {
        badFrontend.accept(floatArrayOf(0f, Float.NaN), firstSample = 0L)
        error("must reject NaN")
    } catch (_: IllegalArgumentException) {}
    badFrontend.accept(
        floatArrayOf(0f),
        firstSample = 2L,
    ) // Invalid initial block must not bind clock.
    try {
        badFrontend.accept(floatArrayOf(0f), firstSample = 4L)
        error("must reject gap")
    } catch (_: IllegalArgumentException) {}
    println("PASS frontend synthetic waveform, noise, malformed samples, gap, chunking")
}
