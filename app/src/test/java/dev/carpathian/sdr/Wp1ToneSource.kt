package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Deterministic native-precision test input, independent of hardware capabilities. */
internal class Wp1ToneSource(center: Long) : SdrSource {
    companion object {
        const val RATE = 2_000_000
        const val BLOCK_COMPLEX = 4032
        const val FIRST_OFFSET = 300_000
        private const val PERIOD_COMPLEX = 4000
    }

    override val capabilities =
        Capabilities(
            name = "WP1 synthetic CS16 · +300/+320 kHz AM",
            sampleFormat = SampleFormat.CS16_LE,
            sampleRates = setOf(RATE),
            frequencyRangeHz =
                (center - RATE / 2 + 125_000).coerceAtLeast(1)..(center + RATE / 2 - 125_000),
            maxComplexSamplesPerBlock = BLOCK_COMPLEX,
            kind = SourceKind.SYNTHETIC,
        )

    private val closed = AtomicBoolean(false)

    override fun stream(config: RadioConfig, listener: SdrSource.Listener) {
        validateConfig(config)
        val period = ByteArray(PERIOD_COMPLEX * 4)
        for (i in 0 until PERIOD_COMPLEX) {
            val time = 2 * PI * i / RATE
            val a = 4096 * (1 + 0.3 * cos(1000 * time))
            val b = 4096 * (1 + 0.3 * cos(1500 * time))
            val re = (a * cos(FIRST_OFFSET * time) + b * cos(320_000 * time)).roundToInt()
            val im = (a * sin(FIRST_OFFSET * time) + b * sin(320_000 * time)).roundToInt()
            period[4 * i] = re.toByte()
            period[4 * i + 1] = (re shr 8).toByte()
            period[4 * i + 2] = im.toByte()
            period[4 * i + 3] = (im shr 8).toByte()
        }
        val block = ByteArray(BLOCK_COMPLEX * 4)
        val start = System.nanoTime()
        var first = 0L
        listener.onReady(capabilities.name)
        while (!closed.get()) {
            var from = (first % PERIOD_COMPLEX).toInt() * 4
            var to = 0
            while (to < block.size) {
                val count = minOf(block.size - to, period.size - from)
                period.copyInto(block, to, from, from + count)
                from = 0
                to += count
            }
            listener.onBlock(BorrowedIqBlock(block, block.size, SampleFormat.CS16_LE, first))
            first += BLOCK_COMPLEX
            val deadline = start + first * 500L
            while (!closed.get()) {
                val wait = deadline - System.nanoTime()
                if (wait <= 0) break
                LockSupport.parkNanos(wait)
            }
        }
    }

    override fun tune(frequencyHz: Long) = error("Synthetic source has a fixed center")

    override fun close() {
        closed.set(true)
    }
}
