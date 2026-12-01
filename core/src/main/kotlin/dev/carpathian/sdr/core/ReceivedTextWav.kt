package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.textpaint.PaintHint
import dev.carpathian.sdr.core.textpaint.PaintTarget

/** Capture metadata for a received message. Frame zero is the first retained audio sample. */
data class ReceivedTextWav(val onset: Long, val hz: Long, val startedAt: Long, val source: String) {
    fun encode() = "1/$onset/$hz/$startedAt/$source"

    fun view(rate: Int, frames: Long): PaintHint {
        val first = (onset - rate * 48L / 1000).coerceAtLeast(0L)
        return PaintHint(
            PaintTarget.WAV,
            first,
            minOf(frames - first, rate.toLong()).toInt(),
            16000,
        )
    }

    companion object {
        fun parse(text: String): ReceivedTextWav? {
            val fields = text.split('/')
            if (fields.size != 5 || fields[0] != "1") return null
            val onset = fields[1].toLongOrNull()?.takeIf { it >= 0 } ?: return null
            val hz =
                fields[2].toLongOrNull()?.takeIf { it in FrequencyInput.RADIO_RANGE_HZ }
                    ?: return null
            val time = fields[3].toLongOrNull()?.takeIf { it >= 0 } ?: return null
            if (fields[4] !in setOf("USB", "REPLAY", "TEST", "UNKNOWN")) return null
            return ReceivedTextWav(onset, hz, time, fields[4])
        }
    }
}
