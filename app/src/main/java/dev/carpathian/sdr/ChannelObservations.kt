package dev.carpathian.sdr

import dev.carpathian.sdr.core.ReceiverSettings
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class ChannelObservation(
    val source: Long,
    val generation: Int,
    val revision: Long,
    val epoch: Long,
    val centerHz: Long,
    val offsetHz: Int,
    val receiver: ReceiverSettings,
    val timeMs: Long,
    val levelDbfs: Float,
    val inputMs: Long = timeMs,
) {
    val frequencyHz
        get() = centerHz + offsetHz
}

/**
 * Only populated while a recall/scanner subscribes; accepted PCM path never waits for a consumer.
 */
internal class ChannelObservations {
    private val watchers = AtomicInteger()
    private val mutable = MutableStateFlow<ChannelObservation?>(null)
    val state = mutable.asStateFlow()

    fun watch(): () -> Unit {
        watchers.incrementAndGet()
        val closed = java.util.concurrent.atomic.AtomicBoolean()
        return {
            if (closed.compareAndSet(false, true) && watchers.decrementAndGet() == 0)
                mutable.value = null
        }
    }

    fun publish(
        source: Long,
        settings: Wp1Stream.Settings,
        epoch: Long,
        level: Float,
        throughPcm: Long,
    ) {
        if (watchers.get() == 0) return
        mutable.value =
            ChannelObservation(
                source,
                settings.generation,
                settings.revision,
                epoch,
                settings.center,
                settings.offset,
                settings.receiver,
                System.nanoTime() / 1_000_000,
                level,
                throughPcm / 64, // Fixed 64 kHz native PCM clock, before Android playback.
            )
    }
}
