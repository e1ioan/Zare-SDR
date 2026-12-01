package dev.carpathian.sdr.core

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.math.*

/**
 * Synthetic centered FM (2/4/50 kHz deviation) or 50%-depth AM: 1 kHz audio. Not a hardware test. A
 * block spans whole modulation cycles at both supported sample rates.
 */
class TestToneSource(
    private val deviationHz: Int = 50_000,
    private val amplitudeModulation: Boolean = false,
    private val sideband: Int = 0,
) : SdrSource {
    init {
        require(sideband in -1..1)
        require(deviationHz in listOf(2000, 4000, 50000))
    }

    override val capabilities =
        Capabilities(
            if (sideband != 0) "SIMULATED SSB · 1 kHz tone"
            else if (amplitudeModulation) "SIMULATED AM · 1 kHz audio / 50% depth"
            else "SIMULATED FM · 1 kHz audio / $deviationHz Hz deviation",
            kind = SourceKind.SYNTHETIC,
            sampleRates = setOf(1_024_000, 2_048_000),
        )
    private val closed = AtomicBoolean(false)

    override fun stream(config: RadioConfig, listener: SdrSource.Listener) {
        check(!closed.get()) { "Source already closed" }
        capabilities.validate(config)
        val block = ByteArray(32768)
        var phase = 0.0
        for (i in block.indices step 2) {
            phase +=
                2 * PI * deviationHz * sin(2 * PI * 1000 * (i / 2) / config.sampleRate) /
                    config.sampleRate
            phase %= 2 * PI
            if (sideband != 0) {
                val angle = sideband * 2 * PI * 1000 * (i / 2) / config.sampleRate
                block[i] = (127.5 + 60 * cos(angle)).roundToInt().toByte()
                block[i + 1] = (127.5 + 60 * sin(angle)).roundToInt().toByte()
            } else if (amplitudeModulation) {
                val envelope = 60 * (1 + 0.5 * sin(2 * PI * 1000 * (i / 2) / config.sampleRate))
                block[i] = (127.5 + envelope).roundToInt().toByte()
                block[i + 1] = 128.toByte()
            } else {
                block[i] = (127.5 + 80 * cos(phase)).roundToInt().toByte()
                block[i + 1] = (127.5 + 80 * sin(phase)).roundToInt().toByte()
            }
        }
        listener.onReady(capabilities.name)
        var deadline = System.nanoTime()
        var first = 0L
        while (!closed.get()) {
            listener.onBlock(BorrowedIqBlock(block, block.size, SampleFormat.CU8, first))
            first += block.size / 2
            deadline += (block.size / 2L) * 1_000_000_000L / config.sampleRate
            LockSupport.parkNanos((deadline - System.nanoTime()).coerceAtLeast(0))
        }
    }

    override fun tune(frequencyHz: Long) = Unit

    override fun close() {
        closed.set(true)
    }
}
