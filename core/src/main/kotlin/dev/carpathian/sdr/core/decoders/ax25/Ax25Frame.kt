package dev.carpathian.sdr.core.decoders.ax25

/** An address preserves the C/H bit (command/response in endpoints, repeated in path). */
data class Ax25Address(val callsign: String, val ssid: Int, val highBit: Boolean) {
    val text: String
        get() = callsign + if (ssid == 0) "" else "-$ssid"
}

/** Immutable wire bytes include little-endian FCS. Non-UI control formats remain raw. */
class Ax25Frame
private constructor(bytes: ByteArray, addresses: List<Ax25Address>, val control: Int) {
    private val wire = bytes.copyOf()
    val destination = addresses[0]
    val source = addresses[1]
    private val path = addresses.drop(2)
    val digipeaters: List<Ax25Address>
        get() = path.toList()

    val isUi: Boolean
        get() = control and 0xef == 0x03

    val pid: Int?
        get() = if (isUi) wire[addressEnd + 1].toInt() and 255 else null

    private val addressEnd = addresses.size * 7

    fun copyWire(): ByteArray = wire.copyOf()

    /** For non-UI frames this is the uninterpreted remainder AFTER the first control octet. */
    fun copyInformation(): ByteArray =
        wire.copyOfRange(addressEnd + if (isUi) 2 else 1, wire.size - 2)

    companion object {
        const val MAX_WIRE_BYTES = 2048

        /** AX.25/X.25 CRC-16, reflected polynomial, init FFFF; valid residue F0B8. */
        fun crc(bytes: ByteArray): Int {
            var crc = 0xffff
            for (b in bytes) {
                crc = crc xor (b.toInt() and 255)
                repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8408 else crc ushr 1 }
            }
            return crc
        }

        fun parse(bytes: ByteArray): Ax25Frame? {
            if (bytes.size !in 17..MAX_WIRE_BYTES || crc(bytes) != 0xf0b8) return null
            val addresses = ArrayList<Ax25Address>(10)
            var pos = 0
            while (true) {
                if (addresses.size == 10 || pos + 7 > bytes.size - 3) return null
                val name = StringBuilder(6)
                var padding = false
                for (i in 0..5) {
                    val b = bytes[pos + i].toInt() and 255
                    if (b and 1 != 0) return null
                    val c = (b ushr 1).toChar()
                    if (c == ' ') padding = true
                    else {
                        if (padding || c !in 'A'..'Z' && c !in '0'..'9') return null
                        name.append(c)
                    }
                }
                if (name.isEmpty()) return null
                val s = bytes[pos + 6].toInt() and 255
                addresses.add(Ax25Address(name.toString(), (s ushr 1) and 15, s and 128 != 0))
                pos += 7
                if (s and 1 != 0) break
            }
            if (addresses.size < 2 || pos >= bytes.size - 2) return null
            val ctrl = bytes[pos].toInt() and 255
            if (ctrl and 0xef == 3 && pos + 2 > bytes.size - 2) return null
            return Ax25Frame(bytes, addresses, ctrl)
        }
    }
}

/** Bounded raw HDLC assembly. Input bits have already been NRZI decoded. */
class HdlcFramer(private val emit: (Ax25Frame) -> Unit) {
    private val bits = BooleanArray(Ax25Frame.MAX_WIRE_BYTES * 8 * 6 / 5 + 16)
    private var size = 0
    private var shift = 0
    private var ones = 0
    private var collecting = false
    var rejected: Long = 0
        private set

    fun reset() {
        size = 0
        shift = 0
        ones = 0
        collecting = false
    }

    fun bit(value: Boolean) {
        shift = ((shift shl 1) or if (value) 1 else 0) and 255
        if (collecting) {
            if (size == bits.size) {
                collecting = false
                size = 0
                rejected++
            } else bits[size++] = value
        }
        if (shift == 0x7e) {
            if (collecting && size > 8) decode(size - 8)
            collecting = true
            size = 0
            ones = 0
        } else {
            ones = if (value) ones + 1 else 0
            if (ones >= 7) {
                if (collecting && size > 7) rejected++
                collecting = false
                size = 0
            }
        }
    }

    private fun decode(end: Int) {
        val bytes = ByteArray(Ax25Frame.MAX_WIRE_BYTES)
        var count = 0
        var run = 0
        for (i in 0 until end) {
            val bit = bits[i]
            if (run == 5) {
                if (bit) {
                    rejected++
                    return
                }
                run = 0
                continue
            }
            if (count == bytes.size * 8) {
                rejected++
                return
            }
            if (bit) bytes[count / 8] = (bytes[count / 8].toInt() or (1 shl (count % 8))).toByte()
            count++
            run = if (bit) run + 1 else 0
        }
        if (count % 8 != 0 || run == 5) {
            rejected++
            return
        }
        val frame = Ax25Frame.parse(bytes.copyOf(count / 8))
        if (frame == null) rejected++ else emit(frame)
    }
}
