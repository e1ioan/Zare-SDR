package dev.carpathian.sdr.core.decoders

import kotlin.math.*

/**
 * PD timings are milliseconds, Y0 / Cr / Cb / Y1, one sync per line pair. All validated PD modes
 * share this engine and the same typed image interface.
 */
data class PdMode(
    val name: String,
    val vis: Int,
    val width: Int,
    val height: Int,
    val pixelMs: Double,
    val syncMs: Double = 20.0,
    val porchMs: Double = 2.08,
) {
    val scanMs
        get() = width * pixelMs

    val pairMs
        get() = syncMs + porchMs + 4 * scanMs

    companion object {
        val PD50 = PdMode("PD50", 93, 320, 256, 0.286)
        val PD90 = PdMode("PD90", 99, 320, 256, 0.532)
        val PD120 = PdMode("PD120", 95, 640, 496, 0.190)
        val PD180 = PdMode("PD180", 96, 640, 496, 0.286)
        val supported: List<PdMode> = listOf(PD50, PD90, PD120, PD180)

        fun fromVis(vis: Int): PdMode? = supported.firstOrNull { it.vis == vis }
    }
}

/**
 * Streaming real PCM → complex baseband FIR → phase discriminator → validated VIS → sync-anchored
 * PD line pairs. No sample blocks/whole WAV retained.
 */
class PdSstvDecoder(
    private val allowedModes: Set<String> = PdMode.supported.map { it.name }.toSet()
) : PcmDecoder {
    override val id = "sstv-pd"
    override val sampleRate = 16000

    override fun open(emit: (DecoderOutput) -> Unit): DecoderSession = Engine(emit, allowedModes)

    private class Engine(
        private val emit: (DecoderOutput) -> Unit,
        private val allowedModes: Set<String>,
    ) : DecoderSession {
        private val demod = ToneDiscriminator()
        private val frequencies = FloatArray(32768) { Float.NaN }
        private var clock = DecoderClock(16000, 16000, 0)
        private var expected = -1L
        private var originTick = 0L
        private var tick = 0L
        private var classifySum = 0.0
        private var classifyCount = 0
        private var classified = 0
        private var transitionBlocks = 0
        private var runStart = 0L
        private var headerState = 0
        private var candidate = -1L
        private var offset = 0.0
        private var mode: PdMode? = null
        private var pixels = IntArray(0)
        private var rows = 0
        private var firstTick = 0L
        private var lastSync = -1L
        private var syncRun = -1L
        private var dataStart = -1.0
        private var closed = false
        private var inputEnded = false

        override fun reset(clock: DecoderClock, reason: String) {
            interrupt(Disposition.PARTIAL, reason)
            inputEnded = false
            this.clock = clock
            originTick =
                ceil(clock.sourceFirstSample.toDouble() * 16000 / clock.sourceRate).toLong()
            expected = -1
            demod.reset()
            frequencies.fill(Float.NaN)
            classifySum = 0.0
            classifyCount = 0
            classified = 0
            transitionBlocks = 0
            headerState = 0
            candidate = -1
            syncRun = -1
            offset = 0.0
        }

        override fun process(pcm: FloatArray, count: Int, firstSample: Long) {
            check(!closed && !inputEnded)
            require(count in 0..pcm.size)
            if (expected >= 0 && firstSample != expected) reset(clock, "Decoder clock gap")
            expected = firstSample + count
            repeat(count) { i ->
                tick = firstSample + i - demod.delay
                val frequency = demod.push(pcm[i])
                if (tick >= originTick) accept(frequency)
            }
        }

        private fun at(index: Long): Float =
            if (index < 0 || index > tick || tick - index >= frequencies.size) Float.NaN
            else frequencies[(index % frequencies.size).toInt()]

        private fun mean(center: Double, radius: Int = 16): Double {
            var sum = 0.0
            var count = 0
            val c = center.roundToLong()
            for (i in -radius..radius) {
                val f = at(c + i)
                if (f.isFinite()) {
                    sum += f
                    count++
                }
            }
            return if (count >= radius) sum / count else Double.NaN
        }

        private fun accept(f: Float) {
            frequencies[(tick % frequencies.size).toInt()] = f
            if (mode == null) {
                if (f.isFinite()) classifySum += f else classifySum = Double.NaN
                classifyCount++
                if (classifyCount == 16) {
                    val frequency = classifySum / 16
                    val next =
                        when {
                            abs(frequency - 1900) < 65 -> 1900
                            abs(frequency - 1200) < 65 -> 1200
                            // Bridge brief discriminator transitions, but end the run for sustained
                            // off-header tones (for example an SSTV station identification).
                            else -> {
                                transitionBlocks = minOf(transitionBlocks + 1, 3)
                                if (transitionBlocks <= 2) classified else 0
                            }
                        }
                    if (abs(frequency - 1900) < 65 || abs(frequency - 1200) < 65)
                        transitionBlocks = 0
                    classifyCount = 0
                    classifySum = 0.0
                    if (next != classified) {
                        val boundary = tick - 8
                        val ms = (boundary - runStart) / 16.0
                        when (headerState) {
                            0 ->
                                if (classified == 1900 && ms in 250.0..450.0 && next == 1200)
                                    headerState = 1
                            1 ->
                                headerState =
                                    if (classified == 1200 && ms in 5.0..22.0 && next == 1900) 2
                                    else 0
                            2 -> {
                                if (classified == 1900 && ms in 250.0..450.0 && next == 1200) {
                                    candidate = boundary
                                    offset = mean(boundary - 1600.0) - 1900
                                }
                                headerState = 0
                            }
                        }
                        classified = next
                        runStart = boundary
                    }
                }
                if (candidate >= 0 && tick >= candidate + 4800) validateVis()
            }
            val m = mode ?: return
            val corrected = f - offset
            if (dataStart < 0) {
                if (abs(corrected - 1200) < 75) {
                    if (syncRun < 0) syncRun = tick
                } else if (syncRun >= 0) {
                    val length = tick - syncRun
                    // First pulse may merge with the 30 ms VIS stop bit.
                    if (
                        length in 240..1000 &&
                            (lastSync < 0 || abs((tick - lastSync) - m.pairMs * 16) < 240)
                    ) {
                        lastSync = tick
                        dataStart = tick + m.porchMs * 16
                    }
                    syncRun = -1
                }
                if (
                    mode != null &&
                        tick - (if (lastSync < 0) firstTick else lastSync) > (m.pairMs + 90) * 16
                )
                    interrupt(Disposition.PARTIAL, "Lost line synchronization")
            }
            if (dataStart >= 0) {
                // At finite EOF require the last pixel's complete analysis window,
                // not an unused fractional sample after the final pixel. Normal
                // streaming sync/line cadence remains unchanged.
                val required =
                    if (inputEnded)
                        (dataStart + (4 * m.width - 0.5) * m.pixelMs * 16).roundToLong() + 1.0
                    else dataStart + 4 * m.scanMs * 16
                if (tick >= required) decodePair(m)
            }
        }

        private fun validateVis() {
            val start = candidate
            candidate = -1
            fun tone(ms: Double, hz: Int) = abs(mean(start + ms * 16) - offset - hz) < 65
            if (!tone(15.0, 1200) || !tone(285.0, 1200)) return
            var vis = 0
            var ones = 0
            repeat(8) { bit ->
                val hz = mean(start + (45 + bit * 30) * 16.0) - offset
                val value =
                    when {
                        abs(hz - 1100) < 65 -> 1
                        abs(hz - 1300) < 65 -> 0
                        else -> return
                    }
                ones += value
                if (bit < 7) vis = vis or (value shl bit)
            }
            if (ones % 2 != 0) return
            val m = PdMode.fromVis(vis)?.takeIf { it.name in allowedModes } ?: return
            mode = m
            rows = 0
            pixels = IntArray(m.width * m.height) { 0xff000000.toInt() }
            firstTick = start
            lastSync = -1
            syncRun = tick
            dataStart = -1.0
            emit(DecoderOutput.Detected(m.name, start, 16000, clock))
            emit(
                DecoderOutput.Status(
                    "SYNCHRONIZING",
                    "Validated ${m.name} VIS; waiting for line sync",
                    0f,
                )
            )
        }

        private fun decodePair(m: PdMode) {
            var invalid = 0
            fun value(channel: Int, x: Int): Double {
                val time = dataStart + (channel * m.width + x + 0.5) * m.pixelMs * 16
                val frequency = mean(time, 1) - offset
                if (!frequency.isFinite() || frequency !in 1350.0..2450.0) {
                    invalid++
                    return 0.0
                }
                return ((frequency - 1500) * 255 / 800).coerceIn(0.0, 255.0)
            }
            for (x in 0 until m.width) {
                val y0 = value(0, x)
                val cr = value(1, x) - 128
                val cb = value(2, x) - 128
                val y1 = value(3, x)
                fun rgb(y: Double): Int {
                    fun byte(v: Double) = v.roundToInt().coerceIn(0, 255)
                    return (255 shl 24) or
                        (byte(y + 1.402 * cr) shl 16) or
                        (byte(y - 0.344136 * cb - 0.714136 * cr) shl 8) or
                        byte(y + 1.772 * cb)
                }
                pixels[rows * m.width + x] = rgb(y0)
                pixels[(rows + 1) * m.width + x] = rgb(y1)
            }
            if (invalid > m.width / 3) {
                interrupt(Disposition.PARTIAL, "Too many invalid picture tones")
                return
            }
            rows += 2
            dataStart = -1.0
            syncRun = -1
            if (rows == m.height) {
                image(Disposition.COMPLETE, "All line pairs synchronized")
                emit(DecoderOutput.Status("COMPLETE", "${m.name} complete", 1f))
                mode = null
                headerState = 0
            } else if (rows % 8 == 0) {
                image(Disposition.PROGRESS, "")
                emit(
                    DecoderOutput.Status(
                        "RECEIVING",
                        "${m.name}: $rows/${m.height} rows",
                        rows.toFloat() / m.height,
                    )
                )
            }
        }

        private fun image(disposition: Disposition, reason: String) {
            val m = mode ?: return
            emit(
                DecoderOutput.Image(
                    ImageSnapshot(m.name, m.width, m.height, rows, pixels),
                    disposition,
                    firstTick,
                    tick,
                    16000,
                    reason,
                    clock,
                )
            )
        }

        private fun interrupt(disposition: Disposition, reason: String) {
            if (mode != null) {
                image(disposition, reason)
                emit(DecoderOutput.Status(disposition.name, reason.take(500)))
            }
            mode = null
            pixels = IntArray(0)
            rows = 0
            dataStart = -1.0
            lastSync = -1
            syncRun = -1
        }

        override fun endOfInput() {
            if (inputEnded || closed) return
            inputEnded = true
            // Finish only the delayed frequency estimates centered inside actual
            // decoder PCM. Never advance the source/image clock past its real EOF.
            if (expected > originTick && mode != null) {
                var center = expected - demod.delay
                demod.finish { frequency ->
                    tick = center++
                    if (tick >= originTick && tick < expected) accept(frequency)
                }
            }
            interrupt(Disposition.PARTIAL, "End of input before complete image")
        }

        override fun close() {
            if (!closed) {
                interrupt(Disposition.CANCELLED, "Decoder cancelled")
                closed = true
            }
        }
    }
}

/**
 * 63-tap complex lowpass at 1900 Hz. FIR group delay is removed from emitted ticks. Phase
 * difference represents frequency over adjacent samples. Weak audio is invalid.
 */
internal class ToneDiscriminator {
    val delay = 31
    private val re = DoubleArray(63)
    private val im = DoubleArray(63)
    private val kernel =
        DoubleArray(63) { i ->
            val t = i - 31
            val fc = 1200.0 / 16000
            (if (t == 0) 2 * fc else sin(2 * PI * fc * t) / (PI * t)) *
                (0.54 - 0.46 * cos(2 * PI * i / 62))
        }
    private var cursor = 0
    private var phase = 0.0
    private var previousRe = 0.0
    private var previousIm = 0.0

    fun reset() {
        re.fill(0.0)
        im.fill(0.0)
        cursor = 0
        phase = 0.0
        previousRe = 0.0
        previousIm = 0.0
    }

    /**
     * Close the finite FIR window. Zero-valued unavailable taps are internal filter boundary
     * conditions, not PCM/time appended to the source. Caller consumes only the delay estimates
     * whose centers precede the ORIGINAL input EOF.
     */
    fun finish(output: (Float) -> Unit) {
        repeat(delay) { output(push(0f)) }
    }

    fun push(value: Float): Float {
        val v = if (value.isFinite()) value.toDouble() else 0.0
        re[cursor] = v * cos(phase)
        im[cursor] = -v * sin(phase)
        phase += 2 * PI * 1900 / 16000
        if (phase > 2 * PI) phase -= 2 * PI
        var r = 0.0
        var q = 0.0
        for (i in kernel.indices) {
            val at = (cursor - i + 63) % 63
            r += re[at] * kernel[i]
            q += im[at] * kernel[i]
        }
        cursor = (cursor + 1) % 63
        val angle = atan2(q * previousRe - r * previousIm, r * previousRe + q * previousIm)
        val valid = r * r + q * q > 1e-8 && previousRe * previousRe + previousIm * previousIm > 1e-8
        previousRe = r
        previousIm = q
        return if (valid) (1900 + angle * 16000 / (2 * PI)).toFloat() else Float.NaN
    }
}
