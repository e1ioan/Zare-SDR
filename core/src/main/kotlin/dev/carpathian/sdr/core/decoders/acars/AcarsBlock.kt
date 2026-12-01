package dev.carpathian.sdr.core.decoders.acars

import dev.carpathian.sdr.core.decoders.PacketClock
import dev.carpathian.sdr.core.decoders.PacketReport

/** An uncorrected, odd-parity and BCS-validated radio block. No aircraft location is inferred. */
class AcarsBlock
private constructor(
    bytes: ByteArray,
    override val source: PacketClock,
    override val observedSample: Long,
    val mode: Char,
    val address: String,
    val acknowledgement: Int,
    val label: String,
    val blockId: Char,
    val terminator: Int,
    val body: String,
    val messageNumber: String?,
    val flightId: String?,
    val text: String,
) : PacketReport {
    override val protocol = "acars"
    private val wire = bytes.copyOf()
    /** From SOH through BCS and DEL inclusive; parity retained. Each read is an owned copy. */
    val rawBytes: ByteArray
        get() = wire.copyOf()

    val moreBlocks: Boolean
        get() = terminator == 0x17

    val downlink: Boolean
        get() = blockId in '0'..'9'

    companion object {
        const val MAX_WIRE_BYTES = 238 // SOH + 13 header/STX + 220 text + suffix + BCS + DEL

        /** BCS is CRC-16/KERMIT over MODE through ETX/ETB, INCLUDING parity, excluding SOH/DEL. */
        fun crc(bytes: ByteArray, from: Int = 0, until: Int = bytes.size): Int {
            require(from in 0..bytes.size && until in from..bytes.size)
            var c = 0
            for (i in from until until) {
                c = c xor (bytes[i].toInt() and 255)
                repeat(8) { c = (c ushr 1) xor (if (c and 1 != 0) 0x8408 else 0) }
            }
            return c
        }

        fun parse(wire: ByteArray, source: PacketClock, observedSample: Long): AcarsBlock? {
            require(observedSample >= 0)
            source.utcMillis(observedSample) // detect timestamp overflow before publication
            if (
                wire.size !in 17..MAX_WIRE_BYTES ||
                    wire[0] != 1.toByte() ||
                    wire.last() != 0x7f.toByte()
            )
                return null
            val end = wire.size - 4
            val term = wire[end].toInt() and 127
            if (term != 3 && term != 0x17) return null
            for (i in 0..end) if (Integer.bitCount(wire[i].toInt() and 255) % 2 != 1) return null
            if (crc(wire, 1, wire.size - 1) != 0) return null
            fun ch(i: Int) = (wire[i].toInt() and 127).toChar()
            fun str(a: Int, b: Int) = (a until b).map(::ch).joinToString("")
            // Header has MODE, seven address characters, ACK, two label characters, BI, then STX or
            // ETX.
            val sot = ch(13).code
            if (sot != 2 && !(sot == 3 && end == 13)) return null
            if ((1..8).any { ch(it).code !in 32..126 } || ch(12).code !in 32..126) return null
            if (sot == 2 && end < 14) return null
            val body = if (sot == 2) str(14, end) else ""
            val down = ch(12) in '0'..'9'
            val number = if (down && body.length >= 4) body.take(4) else null
            val flight = if (down && body.length >= 10) body.substring(4, 10) else null
            val text =
                if (flight != null) body.drop(10) else if (number != null) body.drop(4) else body
            return AcarsBlock(
                wire,
                source,
                observedSample,
                ch(1),
                str(2, 9),
                ch(9).code,
                str(10, 12),
                ch(12),
                term,
                body,
                number,
                flight,
                text,
            )
        }
    }
}
