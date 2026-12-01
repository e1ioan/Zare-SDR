package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import kotlin.math.abs

internal data class FavoriteScanOptions(
    val includeOther: Boolean = false,
    val frequencyOrder: Boolean = false,
    val observationMs: Long = 500,
    val resumeMs: Long = 2000,
    val thresholdDbfs: Int = -75,
) {
    init {
        require(observationMs in 250..3000 && resumeMs in 0..10000)
        require(thresholdDbfs in -100..-20)
    }

    fun observeMs(channel: Channel, nco: Boolean): Long =
        maxOf(
            if (nco) minOf(observationMs, 350) else observationMs,
            when (channel.decoder) {
                "YSF",
                "DSTAR",
                "DMR",
                "M17" -> 1200
                null -> 0
                else -> 2000
            },
        )

    fun threshold(channel: Channel) = channel.squelchDbfs?.takeIf { it != -120 } ?: thresholdDbfs
}

internal object FavoriteScanPolicy {
    fun exclusion(channel: Channel, options: FavoriteScanOptions): String? =
        when {
            !channel.favorite -> "Not a favorite"
            options.includeOther -> null
            channel.decoder in digitalVoiceDecoders -> null
            channel.decoder != null -> "${channel.decoder} is excluded by voice-only scanning"
            channel.mode == DemodMode.WFM -> "WFM broadcast is excluded by voice-only scanning"
            else -> null
        }

    fun order(channels: List<Channel>, options: FavoriteScanOptions): List<Channel> =
        channels
            .filter { it.favorite }
            .distinctBy { it.id }
            .let { if (options.frequencyOrder) it.sortedBy { c -> c.freqHz } else it.toList() }

    /** Same capture/rate/gain, whole branch bandwidth plus the receiver's reserved edge margin. */
    fun fitsSpan(current: RadioState, preset: StationPreset, decoder: String?): Boolean {
        val same =
            current.config.sampleRate == preset.radio.sampleRate &&
                current.config.gainIndex == preset.radio.gainIndex
        val offset = abs(preset.radio.frequencyHz - current.config.frequencyHz)
        val margin = maxOf(125000, preset.receiver.bandwidthHz / 2 + 16000)
        return same &&
            offset + margin <= current.usableBandwidthHz / 2 &&
            (decoder == null ||
                decoderSupports(
                    decoder,
                    current.decoderTuningAt(
                        preset.radio.frequencyHz,
                        current.config.frequencyHz,
                        current.config.sampleRate,
                        preset.receiver,
                    ),
                    "single",
                ))
    }
}

/** ID-based, session-only exclusions. A snapshot never changes the saved favorites order. */
internal class FavoriteScanCursor(channels: List<Channel>, val options: FavoriteScanOptions) {
    val channels = FavoriteScanPolicy.order(channels, options)
    val excluded = linkedMapOf<String, String>()
    val lockouts = linkedSetOf<String>()
    private var index = -1

    init {
        require(this.channels.size <= 10000) { "Too many favorites to scan" }
        this.channels.forEach { c ->
            FavoriteScanPolicy.exclusion(c, options)?.let { excluded[c.id] = it }
        }
    }

    fun next(): Channel? {
        repeat(channels.size) {
            index = (index + 1) % channels.size
            val c = channels[index]
            if (c.id !in excluded && c.id !in lockouts) return c
        }
        return null
    }

    fun position() = index + 1

    fun exclude(id: String, reason: String) {
        if (channels.any { it.id == id }) excluded[id] = reason
    }

    fun lockout(id: String) {
        if (channels.any { it.id == id }) lockouts += id
    }
}

/** Hysteresis and brief opening debounce. All times are monotonic accepted-observation times. */
internal class ScanActivityGate(private val threshold: Float) {
    private var aboveSince: Long? = null
    private var lastObservation: Long? = null
    private var lastActive: Long? = null
    var open = false
        private set

    var audible = false
        private set

    fun observe(timeMs: Long, level: Float, decodedCall: Boolean = false): Boolean {
        if (lastObservation?.let { timeMs <= it } == true) return open
        if (lastObservation?.let { timeMs - it > 500 } == true) {
            open = false
            aboveSince = null
            lastActive = null
        }
        lastObservation = timeMs
        audible = false
        if (decodedCall) {
            open = true
            audible = true
            lastActive = timeMs
            return true
        }
        if (!level.isFinite()) {
            aboveSince = null
            return open
        }
        if (level >= if (open) threshold - 3f else threshold) {
            if (aboveSince == null) aboveSince = timeMs
            if (open || timeMs - aboveSince!! >= 80) {
                open = true
                audible = true
                lastActive = timeMs
            }
        } else aboveSince = null
        return open
    }

    fun quietFor(timeMs: Long): Long =
        lastActive?.let { (timeMs - it).coerceAtLeast(0) } ?: Long.MAX_VALUE
}
