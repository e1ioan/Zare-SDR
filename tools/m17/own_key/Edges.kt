package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*

private fun crc(b: ByteArray, length: Int = b.size): Int {
    var value = 65535
    for (i in 0 until length) {
        value = value xor ((b[i].toInt() and 255) shl 8)
        repeat(8) {
            value = ((value shl 1) xor (if (value and 32768 != 0) 0x5935 else 0)) and 65535
        }
    }
    return value
}

private fun link(type: Int, alternate: Boolean = false): ByteArray {
    val b = ByteArray(30) { it.toByte() }
    b[12] = (type ushr 8).toByte()
    b[13] = type.toByte()
    if (alternate) b[20] = (b[20].toInt() xor 1).toByte()
    val crc = crc(b, 28)
    b[28] = (crc ushr 8).toByte()
    b[29] = crc.toByte()
    return b
}

internal fun checkEdges() {
    val key = ByteArray(16) { it.toByte() }
    val aes = link(0x395)
    val observed = mutableListOf<M17Event>()
    val used = mutableListOf<Pair<Int, List<Byte>>>()
    var clock = 0L
    fun decoder() =
        M17Protocol(250000, M17KeyProfile.AES_128) { p, b, fn, data ->
            used.add(fn to b.slice(14..27))
            M17CryptoNative.openPayload(p.number, key, b, fn, data)
        }
    var decoder = decoder()
    fun accept(k: Int, b: ByteArray, good: Boolean = true) {
        decoder.accept(k, good, b, clock, observed::add)
        clock += 10000
    }
    fun stream(fn: Int, i: Int, lsf: ByteArray = aes, good: Boolean = true) {
        val b = ByteArray(30)
        b[0] = (fn ushr 8).toByte()
        b[1] = fn.toByte()
        lsf.copyInto(b, 18, i * 5, i * 5 + 5)
        b[23] = (i shl 5).toByte()
        accept(2, b, good)
    }
    // Late entry requires six consecutive CRC-valid LICH fragments and uses the actual high FN.
    repeat(6) { stream(0x7000 + it, it) }
    check(used.map { it.first } == listOf(0x7005))
    // Repeated frame, then stale fragment/clock gap: no output until complete reconstruction.
    stream(0x7005, 5)
    check(used.size == 1)
    clock += 20000
    repeat(6) { stream(0x7010 + it, it) }
    check(used.map { it.first } == listOf(0x7005, 0x7015))
    // New nonce in LICH suspends at the first changed piece, even with identical callsigns/TYPE.
    val rotated = link(0x395, true)
    val n = used.size
    repeat(6) { stream(0x7016 + it, it, rotated) }
    check(used.size == n + 5 && used.last().second == rotated.slice(14..27))
    check(observed.filterIsInstance<M17Event.End>().any { it.flush })
    accept(1, aes.copyOf().also { it[29] = (it[29].toInt() xor 1).toByte() })
    val stop = used.size
    stream(0, 0)
    check(used.size == stop)
    for (type in listOf(0x3f5, 0x39d, 0x394, 0x391)) { // reserved subtype, reserved type, nonclear Packet
        observed.clear()
        val b = link(type)
        accept(1, b)
        stream(0, 0, b)
        accept(3, ByteArray(30))
        check(
            observed.filterIsInstance<M17Event.Link>().single().link.protection ==
                "Encrypted · unsupported"
        )
        check(observed.none { it is M17Event.Voice || it is M17Event.Data })
    }
    observed.clear()
    val signed = link(0x395 or 2048)
    accept(1, signed)
    stream(0x7ffa, 0, signed)
    for (fn in 0x7ffb..0x7fff) stream(
        fn or (if (fn == 0x7fff) 32768 else 0),
        (fn - 0x7ffa) % 6,
        signed,
    )
    check(used.size == stop + 1 && observed.filterIsInstance<M17Event.Voice>().size == 1)
    observed.clear()
    val clear = link(0x385)
    accept(1, clear)
    stream(0x8000, 0, clear)
    check(observed.filterIsInstance<M17Event.Voice>().size == 1 && used.size == stop + 1)
    // Ordinary packet SMS still requires its application CRC. A scrambler/AES packet cannot enter
    // it.
    val data = byteArrayOf(5, 65, 0)
    val checksum = crc(data)
    val packet = ByteArray(30)
    data.copyInto(packet)
    packet[3] = (checksum ushr 8).toByte()
    packet[4] = checksum.toByte()
    packet[25] = (128 or (5 shl 2)).toByte()
    for (valid in listOf(true, false)) {
        observed.clear()
        accept(1, link(0x380))
        accept(3, packet.copyOf().also { if (!valid) it[4]++ })
        check(
            observed.filterIsInstance<M17Event.Data>().map { it.sms } ==
                if (valid) listOf("A") else emptyList<String>()
        )
    }
    observed.clear()
    accept(1, aes)
    stream(0, 0, aes, false)
    check(observed.none { it is M17Event.Voice })
    println(
        "PASS loss, late entry, duplicate, nonce change, malformed LSF, reserved TYPE/subtype, encrypted packet, signed tail, stream FEC, clear speech/SMS and bad packet CRC"
    )
}
