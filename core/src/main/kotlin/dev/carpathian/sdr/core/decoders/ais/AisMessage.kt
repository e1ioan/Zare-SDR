package dev.carpathian.sdr.core.decoders.ais

/**
 * Validated radio message. Wire is in octet order, INCLUDING little-endian FCS; AIS application
 * fields are MSB-first within each payload octet.
 */
class AisMessage private constructor(bytes: ByteArray) {
    private val wire = bytes.copyOf()
    val bitLength = (wire.size - 2) * 8
    val type: Int
        get() = unsigned(0, 6)

    val repeat: Int
        get() = unsigned(6, 2)

    val mmsi: Int
        get() = unsigned(8, 30)

    fun copyWire(): ByteArray = wire.copyOf()

    fun copyPayload(): ByteArray = wire.copyOf(wire.size - 2)

    fun unsigned(start: Int, length: Int): Int {
        require(start >= 0 && length in 1..30 && start <= bitLength - length)
        var n = 0
        for (i in start until start + length) n =
            (n shl 1) or ((wire[i / 8].toInt() ushr (7 - i % 8)) and 1)
        return n
    }

    fun signed(start: Int, length: Int): Int {
        val n = unsigned(start, length)
        return if (n and (1 shl (length - 1)) != 0) n - (1 shl length) else n
    }

    fun text(start: Int, characters: Int): String {
        require(characters in 1..27)
        return buildString {
                repeat(characters) {
                    val c = unsigned(start + it * 6, 6)
                    append((if (c < 32) c + 64 else c).toChar())
                }
            }
            .trimEnd('@', ' ')
    }

    companion object {
        const val MAX_WIRE_BYTES = 128 // 1008 application bits + 16 FCS bits

        fun crc(bytes: ByteArray): Int {
            var c = 0xffff
            for (b in bytes) {
                c = c xor (b.toInt() and 255)
                repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0x8408 else c ushr 1 }
            }
            return c
        }

        fun fromWire(bytes: ByteArray): AisMessage? {
            if (bytes.size !in 7..MAX_WIRE_BYTES || crc(bytes) != 0xf0b8) return null
            val m = AisMessage(bytes)
            if (m.type !in 1..63 || m.mmsi !in 1..999_999_999) return null
            return m
        }
    }
}

/** HDLC is deliberately independent of AX.25 addresses/APRS. */
internal class AisHdlc(private val emit: (AisMessage) -> Unit) {
    var onCrcFailure: () -> Unit = {}
    private val bits = BooleanArray(AisMessage.MAX_WIRE_BYTES * 8 * 6 / 5 + 16)
    private var size = 0
    private var shift = 0
    private var ones = 0
    private var collecting = false

    fun bit(value: Boolean) {
        shift = ((shift shl 1) or if (value) 1 else 0) and 255
        if (collecting) {
            if (size == bits.size) {
                collecting = false
                size = 0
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
                collecting = false
                size = 0
            }
        }
    }

    private fun decode(end: Int) {
        val bytes = ByteArray(AisMessage.MAX_WIRE_BYTES)
        var count = 0
        var run = 0
        for (i in 0 until end) {
            val b = bits[i]
            if (run == 5) {
                if (b) return
                run = 0
                continue
            }
            if (count == bytes.size * 8) return
            if (b) bytes[count / 8] = (bytes[count / 8].toInt() or (1 shl (count % 8))).toByte()
            count++
            run = if (b) run + 1 else 0
        }
        if (count % 8 != 0 || run == 5) return
        val wire = bytes.copyOf(count / 8)
        if (wire.size !in 7..AisMessage.MAX_WIRE_BYTES) return
        if (AisMessage.crc(wire) != 0xf0b8) {
            onCrcFailure()
            return
        }
        AisMessage.fromWire(wire)?.let(emit)
    }
}
