package dev.carpathian.sdr

import java.util.concurrent.atomic.AtomicLong

/** Worker-owned YSF frame recovery. The codec receives only admitted clear speech units. */
internal class YsfExternalSpeech {
    companion object {
        private val tokens = AtomicLong(1L shl 60)
    }

    private var token = 0L
    private var ordinal = 0L
    private var profile = -1
    private var generation = -1L

    data class Decoded(val pcm: ShortArray, val erased: Int, val generation: Long)

    fun decode(dt: Int, sub: Boolean, payload: ByteArray): Decoded? {
        val service = ExternalVoiceCodec
        if (!service.available) {
            reset()
            return null
        }
        val revision = service.generation
        val nextProfile = if (dt == 3) 3 else 2
        val start = token == 0L || generation != revision || profile != nextProfile
        if (start) {
            token = tokens.incrementAndGet()
            ordinal = 0
            profile = nextProfile
            generation = revision
        }
        val fields = LongArray(35)
        val bits = ByteArray(55)
        val count = YsfRecovery.read(dt, sub, payload, token, ordinal, fields, bits)
        if (count == 0) return null
        val prefix = if (start) 2 else 0
        val request = LongArray((count + prefix) * 7)
        val packed = ByteArray((count + prefix) * 11)
        if (start) {
            request[7] = 1
            request[8] = profile.toLong()
            request[9] = token
        }
        fields.copyInto(request, prefix * 7, 0, count * 7)
        bits.copyInto(packed, prefix * 11, 0, count * 11)
        bits.fill(0)
        val result =
            try {
                service.process(request, packed)
            } finally {
                packed.fill(0)
            }
        if (
            result == null ||
                result.size != (count + prefix) * 163 ||
                service.generation != revision
        ) {
            reset()
            return null
        }
        try {
            val pcm = ShortArray(count * 160)
            var erased = 0
            for (i in 0 until count) {
                val r = (i + prefix) * 163
                if (
                    result[r] != token || result[r + 1] != ordinal + i || result[r + 2] !in 0L..3L
                ) {
                    reset()
                    return null
                }
                if (result[r + 2] == 1L || result[r + 2] == 2L) erased++
                for (j in 0 until 160) pcm[i * 160 + j] = result[r + 3 + j].toShort()
            }
            ordinal += count
            return Decoded(pcm, erased, revision)
        } finally {
            result.fill(0)
        }
    }

    fun reset() {
        token = 0
        ordinal = 0
        profile = -1
        generation = -1
    }

    fun end() {
        val service = ExternalVoiceCodec
        if (token != 0L && service.available && service.generation == generation)
            service
                .process(longArrayOf(3, profile.toLong(), token, ordinal, 0, 0, 0), ByteArray(11))
                ?.fill(0)
        reset()
    }
}

internal object YsfRecovery {
    init {
        System.loadLibrary("sdr_dmr")
    }

    external fun read(
        dt: Int,
        sub: Boolean,
        payload: ByteArray,
        token: Long,
        ordinal: Long,
        fields: LongArray,
        bits: ByteArray,
    ): Int
}
