package dev.carpathian.sdr.core.textpaint

import dev.carpathian.sdr.core.*
import java.io.File
import java.util.Random
import kotlin.math.*

/**
 * Oscillator phase is a function of absolute file time. Envelopes use fractional column centres.
 */
internal class PaintedSignal(private val plan: PaintPlan) {
    private val rate = plan.paintRate
    private val spec = plan.spec
    private val complex = plan.target == PaintTarget.RF
    private val random = Random(if (complex) 3 else 5)
    private val phase = DoubleArray(spec.rows) { random.nextDouble() * 2 * PI }
    private val step = DoubleArray(spec.rows) { 2 * PI * spec.rowHz(it, spec.rows) / rate }
    private val dc = DoubleArray(spec.rows) { cos(step[it]) }
    private val ds = DoubleArray(spec.rows) { sin(step[it]) }
    private val samplesPerColumn = rate * spec.columnMs / 1000
    private val bursts = plan.timeline()

    private fun paint(
        b: PaintPlan.Burst,
        from: Int,
        count: Int,
        i: FloatArray,
        q: FloatArray,
        out: Int,
    ) {
        val bitmap = plan.pieces[b.piece]
        for (row in 0 until bitmap.rows) {
            var k = from
            while (k < from + count) {
                val x = k / samplesPerColumn - 1.5
                val c = floor(x).toInt()
                val a = if (c in 0 until bitmap.columns) bitmap[row, c].toDouble() else 0.0
                val next =
                    if (c + 1 in 0 until bitmap.columns) bitmap[row, c + 1].toDouble() else 0.0
                val until =
                    min(from + count, max(k + 1, ceil((c + 2.5) * samplesPerColumn).toInt()))
                if (a != 0.0 || next != 0.0) {
                    val angle = phase[row] + step[row] * (b.start + k)
                    var re = cos(angle)
                    var im = sin(angle)
                    var gain = a + (next - a) * (x - c)
                    val slope = (next - a) / samplesPerColumn
                    for (j in k until until) {
                        val at = out + j - from
                        if (complex) {
                            i[at] += (gain * re).toFloat()
                            q[at] += (gain * im).toFloat()
                        } else i[at] += (gain * im).toFloat()
                        val r = re * dc[row] - im * ds[row]
                        im = im * dc[row] + re * ds[row]
                        re = r
                        gain += slope
                    }
                }
                k = until
            }
        }
        val edge = min(b.length / 2, (rate * spec.edgeRampMs / 1000).roundToInt())
        for (j in 0 until count) {
            val distance = min(from + j, b.length - 1 - from - j)
            if (distance < edge) {
                val gain = (.5 - .5 * cos(PI * distance / edge)).toFloat()
                i[out + j] *= gain
                if (complex) q[out + j] *= gain
            }
        }
    }

    /**
     * Only paint intersections with this block. Blank intervals do not advance an independent
     * clock.
     */
    fun read(start: Long, count: Int, i: FloatArray, q: FloatArray) {
        i.fill(0f, 0, count)
        if (complex) q.fill(0f, 0, count)
        var index = bursts.binarySearchBy(start) { it.start }
        if (index < 0) index = (-index - 2).coerceAtLeast(0)
        while (index < bursts.size) {
            val b = bursts[index++]
            if (b.start >= start + count) break
            val first = max(start, b.start)
            val last = min(start + count, b.start + b.length)
            if (first < last)
                paint(
                    b,
                    (first - b.start).toInt(),
                    (last - first).toInt(),
                    i,
                    q,
                    (first - start).toInt(),
                )
        }
    }

    data class Level(val peak: Double, val power: Double)

    fun levels(check: () -> Unit): Level {
        val i = FloatArray(2048)
        val q = FloatArray(i.size)
        var peak = 0.0
        var power = 0.0
        var samples = 0L
        // All preset tones are multiples of 0.25 Hz. Same geometry and phase repeats exactly.
        val cache = mutableMapOf<Pair<Int, Long>, Level>()
        for (b in bursts) {
            val level =
                cache.getOrPut(b.piece to (b.start % (4L * rate))) {
                    var maximum = 0.0
                    var sum = 0.0
                    for (at in 0 until b.length step i.size) {
                        check()
                        val n = min(i.size, b.length - at)
                        i.fill(0f)
                        q.fill(0f)
                        paint(b, at, n, i, q, 0)
                        for (j in 0 until n) {
                            val p = i[j].toDouble() * i[j] + q[j].toDouble() * q[j]
                            maximum = max(maximum, p)
                            sum += p
                        }
                    }
                    Level(sqrt(maximum), sum / b.length)
                }
            peak = max(peak, level.peak)
            power += level.power * b.length
            samples += b.length
        }
        require(peak > 0 && samples > 0) { "Text has no measurable strokes." }
        return Level(peak, power / samples)
    }
}

/**
 * The caller owns an unpublished file. Progress is checked during analysis and every output block.
 */
object PaintedFiles {
    const val CLEAN_DB = 50
    const val NOISE_BAND_HZ = 20_000
    const val DEVIATION_HZ = 2500

    fun write(
        file: File,
        plan: PaintPlan,
        centerHz: Long,
        snrDb: Int? = null,
        progress: (Long, Long) -> Unit = { _, _ -> },
    ) {
        plan.validate()
        val signal = PaintedSignal(plan)
        val level = signal.levels { progress(0, plan.frames) }
        if (plan.target == PaintTarget.WAV) {
            val gain = (10.0.pow(-3.0 / 20) / level.peak).toFloat()
            val pcm = FloatArray(2048)
            PcmWavWriter(file, AUDIO_RATE).use { out ->
                while (out.frames < plan.frames) {
                    progress(out.frames, plan.frames)
                    val n = min(pcm.size.toLong(), plan.frames - out.frames).toInt()
                    signal.read(out.frames, n, pcm, pcm)
                    for (j in 0 until n) pcm[j] *= gain
                    out.write(pcm, n)
                }
                out.finish(plan.hint)
            }
            return
        }
        require(centerHz in 1..1_000_000_000_000L && snrDb in listOf(null, 20, 12, 6, 0))
        val rf = plan.target == PaintTarget.RF
        val reference = if (rf) level.power else 1.0
        val sigma =
            sqrt(reference * IQ_RATE / NOISE_BAND_HZ * 10.0.pow(-(snrDb ?: CLEAN_DB) / 10.0) / 2)
        val scale = .96 / ((if (rf) level.peak else 1.0) + 5 * sigma)
        val rng = Random(11)
        // With many active RF rows the burst RMS can be low relative to its peak.
        // Feed each component's rounding error into its next sample to keep the CU8
        // noise floor inside the specified 20 kHz channel below the added test noise.
        val residual = DoubleArray(2)
        fun quantize(value: Double, component: Int): Byte {
            val noisy = value + rng.nextGaussian().coerceIn(-5.0, 5.0) * sigma
            val sample = 127.5 + noisy * scale * 127.5 + residual[component]
            val code = sample.roundToInt().coerceIn(0, 255)
            if (rf) residual[component] = sample - code
            return code.toByte()
        }
        val block = 8192
        val bytes = ByteArray(2 * block)
        val i = FloatArray(if (rf) block else block * AUDIO_RATE / IQ_RATE + 3)
        val q = FloatArray(if (rf) block else 0)
        var phase = 0.0
        val deviation = 2 * PI * DEVIATION_HZ / IQ_RATE / level.peak
        file.outputStream().buffered().use { stream ->
            SigMfArchive.write(
                stream,
                plan.frames,
                SampleFormat.CU8,
                IQ_RATE,
                hardware = "Synthetic spectrogram text",
                recorder = "Zare spectrogram text",
                paintHint = plan.hint,
            ) { writer ->
                var start = 0L
                while (start < plan.frames) {
                    progress(start, plan.frames)
                    val n = min(block.toLong(), plan.frames - start).toInt()
                    if (rf) signal.read(start, n, i, q)
                    else {
                        val first = start * AUDIO_RATE / IQ_RATE
                        val last = (start + n - 1) * AUDIO_RATE / IQ_RATE + 1
                        signal.read(first, (last - first + 1).toInt(), i, q)
                    }
                    var numerator = (start * AUDIO_RATE % IQ_RATE).toInt()
                    var audioIndex = 0
                    for (j in 0 until n) {
                        if (rf) {
                            bytes[2 * j] = quantize(i[j].toDouble(), 0)
                            bytes[2 * j + 1] = quantize(q[j].toDouble(), 1)
                        } else {
                            val audio =
                                i[audioIndex] +
                                    (i[audioIndex + 1] - i[audioIndex]) *
                                        (numerator.toDouble() / IQ_RATE)
                            phase += deviation * audio
                            if (phase > PI) phase -= 2 * PI else if (phase < -PI) phase += 2 * PI
                            bytes[2 * j] = quantize(cos(phase), 0)
                            bytes[2 * j + 1] = quantize(sin(phase), 1)
                            numerator += AUDIO_RATE
                            if (numerator >= IQ_RATE) {
                                numerator -= IQ_RATE
                                audioIndex++
                            }
                        }
                    }
                    writer.write(BorrowedIqBlock(bytes, 2 * n, SampleFormat.CU8, start), centerHz)
                    start += n
                }
            }
        }
    }
}
