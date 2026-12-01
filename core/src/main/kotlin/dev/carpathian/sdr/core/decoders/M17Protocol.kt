package dev.carpathian.sdr.core.decoders

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

private fun ByteArray.u(i: Int) = this[i].toInt() and 255

private fun ByteArray.word(i: Int) = u(i) * 256 + u(i + 1)

private fun crcGood(b: ByteArray, size: Int): Boolean {
    var crc = 0xffff
    for (i in 0 until size) {
        crc = crc xor (b.u(i) shl 8)
        repeat(8) { crc = ((crc shl 1) xor (if (crc and 0x8000 != 0) 0x5935 else 0)) and 65535 }
    }
    return crc == 0
}

data class M17Fix(
    val latitude: Double,
    val longitude: Double,
    val altitudeM: Double?,
    val courseDeg: Int?,
    val speedKmh: Double?,
    val radiusM: Int?,
)

data class M17PositionReport(
    override val source: IqClock,
    override val observedSample: Long,
    val fraction96000: Int,
    val callsign: String,
    val fix: M17Fix,
) : PacketReport {
    override val protocol = "m17"
}

data class M17Link(
    val source: String,
    val destination: String,
    val type: Int,
    val fix: M17Fix?,
    val keyApplied: Boolean = false,
) {
    val stream
        get() = type and 1 != 0

    val encrypted
        get() = type and 24 != 0

    val protection: String
        get() =
            when {
                !encrypted -> if (signed) "Clear · signed, unverified" else "Clear"
                M17KeyProfile.fromType(type) == null -> "Encrypted · unsupported"
                keyApplied -> "Encrypted · key applied"
                else -> "Encrypted · key needed"
            }

    val signed
        get() = stream && type and 2048 != 0

    val can
        get() = (type ushr 7) and 15

    val dataType
        get() = (type ushr 1) and 3

    val mode
        get() =
            when {
                !stream -> "Packet"
                dataType == 2 -> "Voice 3200"
                dataType == 3 -> "Voice 1600 + data"
                dataType == 1 -> "Stream data"
                else -> "Reserved stream type"
            }

    companion object {
        private const val alphabet = " ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-/."

        private fun address(b: ByteArray, off: Int): String {
            var v = 0L
            for (i in off until off + 6) v = v * 256 + b.u(i)
            if (v == 0xffffffffffffL) return "@ALL"
            if (v == 0L || v >= 268697600000000L) return "Reserved 0x" + v.toString(16)
            return buildString {
                if (v >= 262144000000000L) {
                    append('#')
                    v -= 262144000000000L
                }
                while (v > 0) {
                    append(alphabet[(v % 40).toInt()])
                    v /= 40
                }
            }
        }

        fun parse(b: ByteArray): M17Link? {
            if (b.size != 30 || !crcGood(b, 30)) return null
            val type = b.word(12)
            val src = address(b, 6)
            if (type and 0x78 != 0x20) return M17Link(src, address(b, 0), type, null)
            fun signed24(i: Int) = ((b.word(i) shl 16) or (b.u(i + 2) shl 8)) shr 8
            val flags = b.u(15)
            val lat = signed24(17)
            val lon = signed24(20)
            val bearing = ((flags and 1) shl 8) + b.u(16)
            val velocity = flags and 32 != 0 && bearing < 360
            val fix =
                if (
                    flags and 128 != 0 &&
                        src.firstOrNull()?.isLetterOrDigit() == true &&
                        !src.startsWith("Reserved ") &&
                        lat != -8388608 &&
                        lon != -8388608
                )
                    M17Fix(
                        lat * 90.0 / 8388607,
                        lon * 180.0 / 8388607,
                        if (flags and 64 != 0) b.word(23) * .5 - 500 else null,
                        bearing.takeIf { velocity },
                        if (velocity) (b.word(25) ushr 4) * .5 else null,
                        if (flags and 16 != 0) 1 shl ((flags ushr 1) and 7) else null,
                    )
                else null
            return M17Link(src, address(b, 0), type, fix)
        }
    }
}

sealed interface M17Event {
    data class Link(val link: M17Link) : M17Event

    data class Voice(val mode3200: Boolean, val bits: ByteArray) : M17Event

    data class Data(val protocolId: Int?, val bytes: ByteArray, val sms: String? = null) : M17Event

    data class End(val flush: Boolean) : M17Event

    data class Rejected(val reason: String) : M17Event
}

/** Single owner, one epoch. Input is the FEC-decoded wire frame from the RF worker. */
class M17Protocol(
    private val rate: Int,
    private val selected: M17KeyProfile? = null,
    private val openPayload: ((M17KeyProfile, ByteArray, Int, ByteArray) -> Boolean)? = null,
) {
    private var link: M17Link? = null
    private var lsf: ByteArray? = null
    private val parts = ByteArray(30)
    private var nextPart = 0
    private var priorFn = -1
    private var priorSample = -1L
    private var pendingChange = false
    private val packet = ByteArray(825)
    private var blocks = -1

    private fun boundary(flush: Boolean, emit: (M17Event) -> Unit) {
        if (blocks > 0) emit(M17Event.Rejected("Incomplete packet"))
        if (link != null || flush) emit(M17Event.End(flush))
        link = null
        lsf = null
        nextPart = 0
        priorFn = -1
        priorSample = -1
        pendingChange = false
        blocks = -1
    }

    fun finish(emit: (M17Event) -> Unit) = boundary(false, emit)

    private fun context(bytes: ByteArray, reconstructed: Boolean, emit: (M17Event) -> Unit) {
        val parsed = M17Link.parse(bytes)
        if (parsed == null || (reconstructed && !parsed.stream)) {
            boundary(true, emit)
            emit(M17Event.Rejected("Invalid link setup"))
            return
        }
        val profile = M17KeyProfile.fromType(parsed.type)
        val candidate =
            parsed.copy(keyApplied = profile != null && profile == selected && openPayload != null)
        val old = link
        if (
            old != null &&
                (old.source != candidate.source ||
                    old.destination != candidate.destination ||
                    old.type != candidate.type ||
                    (old.encrypted && lsf?.contentEquals(bytes) != true))
        )
            emit(M17Event.End(true))
        if (candidate != old) emit(M17Event.Link(candidate))
        link = candidate
        lsf = bytes.copyOf()
        pendingChange = false
        blocks = if (!candidate.stream && !candidate.encrypted) 0 else -1
    }

    fun accept(kind: Int, reliable: Boolean, b: ByteArray, sample: Long, emit: (M17Event) -> Unit) {
        require(b.size == 30)
        when (kind) {
            1 -> {
                boundary(link != null, emit)
                if (reliable) {
                    context(b, false, emit)
                    if (link?.stream == false) priorSample = sample
                } else emit(M17Event.Rejected("Link FEC"))
            }
            2 -> stream(reliable, b, sample, emit)
            3 -> packet(reliable, b, sample, emit)
            4 -> boundary(false, emit)
            else -> boundary(true, emit)
        }
    }

    private fun adjacent(sample: Long): Boolean =
        priorSample < 0 || sample - priorSample in rate * 38L / 1000..rate * 42L / 1000

    private fun stream(good: Boolean, b: ByteArray, sample: Long, emit: (M17Event) -> Unit) {
        if (link?.stream == false) boundary(true, emit)
        if (!good) {
            boundary(true, emit)
            emit(M17Event.Rejected("Stream FEC"))
            return
        }
        val fn = b.word(0) and 0x7fff
        val index = b.u(23) ushr 5
        if (priorFn == fn && link != null && !pendingChange) return
        val consecutive = priorFn < 0 || fn == (priorFn + 1) % 32768
        val tail = link?.signed == true && fn >= 0x7ffb
        if (!adjacent(sample) || (!consecutive && !tail)) boundary(true, emit)
        priorFn = fn
        priorSample = sample
        // An identity/type change suspends clear output immediately. META can rotate
        // during a call and is published only after the whole new LSF validates.
        if (
            index in 0..5 &&
                lsf?.let { bytes ->
                    (0..4).any {
                        (link?.encrypted == true || 5 * index + it < 14) &&
                            bytes[5 * index + it] != b[18 + it]
                    }
                } == true
        ) {
            if (!pendingChange) emit(M17Event.End(true))
            pendingChange = true
        }
        if (index == 0) nextPart = 0
        if (index in 0..5 && index == nextPart) {
            b.copyInto(parts, 5 * index, 18, 23)
            if (++nextPart == 6) {
                nextPart = 0
                if (pendingChange || lsf?.contentEquals(parts) != true) {
                    // Re-open a suspended call after the complete six-piece CRC.
                    if (pendingChange) link = null
                    context(parts, true, emit)
                }
            }
        } else nextPart = 0
        val ctx = link
        if (ctx != null && !pendingChange && ctx.stream && !tail && !(ctx.signed && fn >= 0x7ffb)) {
            val payload = b.copyOfRange(2, 18)
            try {
                val profile = M17KeyProfile.fromType(ctx.type)
                val admitted =
                    !ctx.encrypted ||
                        (ctx.keyApplied &&
                            profile != null &&
                            openPayload?.invoke(profile, checkNotNull(lsf), b.word(0), payload) ==
                                true)
                if (admitted)
                    when (ctx.dataType) {
                        2 -> emit(M17Event.Voice(true, payload.copyOf()))
                        3 -> {
                            emit(M17Event.Voice(false, payload.copyOfRange(0, 8)))
                            emit(M17Event.Data(null, payload.copyOfRange(8, 16)))
                        }
                        1 -> emit(M17Event.Data(null, payload.copyOf()))
                    }
            } finally {
                payload.fill(0)
            }
        }
        if (b.u(0) and 128 != 0) boundary(false, emit)
    }

    private fun packet(good: Boolean, b: ByteArray, sample: Long, emit: (M17Event) -> Unit) {
        nextPart = 0
        if (blocks < 0) return
        val final = b.u(25) and 128 != 0
        val counter = (b.u(25) ushr 2) and 31
        val valid =
            good &&
                adjacent(sample) &&
                (if (final) counter in 1..25 else counter == blocks && blocks < 32)
        priorSample = sample
        if (!valid) {
            blocks = -1
            emit(M17Event.Rejected("Packet sequence or FEC"))
            return
        }
        val count = if (final) counter else 25
        b.copyInto(packet, 25 * blocks, 0, count)
        val length = 25 * blocks + count
        blocks++
        if (!final) return
        blocks = -1
        if (length < 3 || !crcGood(packet, length)) {
            emit(M17Event.Rejected("Packet CRC"))
            return
        }
        val first = packet.u(0)
        val width =
            when (first) {
                in 0..127 -> 1
                in 194..223 -> 2
                in 224..239 -> 3
                in 240..247 -> 4
                else -> 0
            }
        if (
            width == 0 || width > length - 2 || (1 until width).any { packet.u(it) and 192 != 128 }
        ) {
            emit(M17Event.Rejected("Packet identifier"))
            return
        }
        var id = if (width == 1) first else first and (127 ushr width)
        for (i in 1 until width) id = (id shl 6) or (packet.u(i) and 63)
        if ((width == 3 && id < 2048) || (width == 4 && id < 65536)) {
            emit(M17Event.Rejected("Noncanonical packet identifier"))
            return
        }
        val data = packet.copyOfRange(width, length - 2)
        val sms =
            if (id == 5) {
                if (data.isEmpty() || data.indexOf(0) != data.lastIndex) {
                    emit(M17Event.Rejected("SMS terminator"))
                    return
                }
                try {
                    Charsets.UTF_8.newDecoder()
                        .decode(ByteBuffer.wrap(data, 0, data.size - 1))
                        .toString()
                } catch (_: CharacterCodingException) {
                    emit(M17Event.Rejected("Invalid UTF-8 SMS"))
                    return
                }
            } else null
        emit(M17Event.Data(id, data, sms))
    }
}
