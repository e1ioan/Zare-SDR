package dev.carpathian.sdr

import java.util.concurrent.atomic.AtomicLong

internal object DstarFullSpeech {
    init {
        System.loadLibrary("sdr_dmr")
    }

    external fun open(): Long

    external fun decode(
        handle: Long,
        bits: ByteArray,
        first: Int,
        total: Int,
        erasure: Boolean,
        pcm: ShortArray,
    ): Int

    external fun close(handle: Long)
}

/** One worker owns one predictor. A provider change starts a completely new speech session. */
internal class DstarSpeech {
    private companion object {
        val tokens = AtomicLong(1L shl 59)
    }

    data class Decoded(val pcm: ShortArray, val outcome: Int, val generation: Long?)

    private var handle = 0L
    private var token = 0L
    private var ordinal = 0L
    private var revision = -1L

    fun decode(bits: ByteArray, first: Int, total: Int, erasure: Boolean): Decoded? {
        if (BuildConfig.DMR_VOICE_ENABLED) {
            if (handle == 0L) handle = DstarFullSpeech.open()
            if (handle == 0L) return null
            val pcm = ShortArray(160)
            val result = DstarFullSpeech.decode(handle, bits, first, total, erasure, pcm)
            return if (result in 0..3) Decoded(pcm, result, null) else null
        }
        val service = ExternalVoiceCodec
        val gen = service.generation
        if (!service.available || service.apiVersion < 2) {
            token = 0
            return null
        }
        val start = token == 0L || revision != gen
        if (start) {
            token = tokens.incrementAndGet()
            ordinal = 0
            revision = gen
        }
        val row = if (start) 2 else 0
        val fields = LongArray((row + 1) * 7)
        if (start) {
            fields[7] = 1
            fields[8] = 4
            fields[9] = token
        }
        longArrayOf(2, 4, token, ordinal, first.toLong(), total.toLong(), if (erasure) 1 else 0)
            .copyInto(fields, row * 7)
        val bytes = ByteArray((row + 1) * 11)
        bits.copyInto(bytes, row * 11)
        val result =
            try {
                service.process(fields, bytes)
            } finally {
                bytes.fill(0)
            }
        try {
            if (
                result == null ||
                    result.size != (row + 1) * 163 ||
                    service.generation != gen ||
                    result[row * 163] != token ||
                    result[row * 163 + 1] != ordinal ||
                    result[row * 163 + 2] !in 0L..3L
            ) {
                token = 0
                return null
            }
            ordinal++
            return Decoded(
                ShortArray(160) { result[row * 163 + 3 + it].toShort() },
                result[row * 163 + 2].toInt(),
                gen,
            )
        } finally {
            result?.fill(0)
        }
    }

    fun end() {
        if (handle != 0L) {
            DstarFullSpeech.close(handle)
            handle = 0
        }
        if (
            token != 0L &&
                ExternalVoiceCodec.apiVersion >= 2 &&
                revision == ExternalVoiceCodec.generation
        )
            ExternalVoiceCodec.process(longArrayOf(3, 4, token, ordinal, 0, 0, 0), ByteArray(11))
                ?.fill(0)
        token = 0
    }
}
