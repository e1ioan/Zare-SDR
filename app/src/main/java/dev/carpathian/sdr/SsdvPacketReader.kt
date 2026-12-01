package dev.carpathian.sdr

import java.io.InputStream

/** Read one aligned raw packet, tolerating short stream reads; return trailing bytes at EOF. */
internal fun readSsdvPacket(input: InputStream, packet: ByteArray): Int {
    require(packet.size in 52..256)
    var count = 0
    while (count < packet.size) {
        val n = input.read(packet, count, packet.size - count)
        if (n < 0) break
        if (n == 0) {
            val byte = input.read()
            if (byte < 0) break
            packet[count++] = byte.toByte()
        } else count += n
    }
    return count
}
