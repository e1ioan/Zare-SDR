package dev.carpathian.sdr

import dev.carpathian.sdr.core.AutoDisplayLevels
import dev.carpathian.sdr.core.RadioConfig
import dev.carpathian.sdr.core.RfSignalEstimate
import dev.carpathian.sdr.core.SpectrumNoise
import dev.carpathian.sdr.core.SpectrumSmoother
import dev.carpathian.sdr.core.WaterfallSpan
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.update

internal fun RadioController.startReceiverSpectrum(s: ReceiverSession, config: RadioConfig) {
    thread(name = "sdr-spectrum") {
        val smoother = SpectrumSmoother()
        val autoLevels = AutoDisplayLevels()
        val wp1 = s.wp1
        val nativeBins = FloatArray(2048)
        val metadata = LongArray(4)
        var sequence = 0L
        var epoch = -1L
        var nativeEpoch = -1L
        var nextStats = 0L
        try {
            while (s.alive.get()) {
                val generation = s.displayEpoch.get()
                val effectiveAverages =
                    Wp1Native.readSpectrum(
                        wp1.handle,
                        Math.toIntExact(generation),
                        sequence,
                        nativeBins,
                        metadata,
                    )
                if (effectiveAverages <= 0) {
                    LockSupport.parkNanos(5_000_000)
                    continue
                }
                sequence = metadata[0]
                val sample = metadata[1]
                val center = metadata[2]
                val currentNativeEpoch = metadata[3]
                val bins = nativeBins.copyOf()
                val now = System.nanoTime()
                if (now >= nextStats) {
                    s.spectrumSummary.set(
                        "WP1 spectrum: frames=$sequence bins=2048 publication <=20Hz"
                    )
                    nextStats = now + 1_000_000_000
                }
                val elapsed =
                    (sample / config.sampleRate) * 1_000_000_000L +
                        (sample % config.sampleRate) * 1_000_000_000L / config.sampleRate
                if (epoch != generation || nativeEpoch != currentNativeEpoch) {
                    smoother.reset()
                    autoLevels.reset()
                    epoch = generation
                    nativeEpoch = currentNativeEpoch
                }
                val levels = autoLevels.process(bins, elapsed, center)
                val smoothed = smoother.process(bins, elapsed, center)
                synchronized(this) {
                    if (
                        session === s &&
                            s.alive.get() &&
                            s.isPoolInputCurrent(Math.toIntExact(generation), center) &&
                            currentNativeEpoch == Wp1Native.epoch(wp1.handle, false)
                    ) {
                        waterfall.append(bins, elapsed, WaterfallSpan(center, config.sampleRate))
                        mutable.update {
                            it.copy(
                                bins = bins,
                                spectrumBins = smoothed,
                                waterfallVersion = waterfall.version,
                                displayLevels = levels,
                                rfSignal =
                                    RfSignalEstimate.measure(
                                        smoothed,
                                        config.sampleRate,
                                        channelOffset,
                                        receiverSettings,
                                        levels.noiseDb,
                                        SpectrumNoise.medianPowerRatio(effectiveAverages),
                                    ),
                            )
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            fail(s, "FFT: ${e.message}")
        } finally {
            wp1.readers.countDown()
        }
    }
}
