package dev.carpathian.sdr.core.decoders.ais

/** Fixed, owned JNI records. Native never transfers a pointer to the pool or its burst ring. */
object AisRecoveryTransfer {
    const val RECORD_BYTES = 146
    const val MAX_RECORDS = 8
    const val BYTES = 2 + MAX_RECORDS * RECORD_BYTES

    internal fun messages(
        bytes: ByteArray,
        source: AisIqSource,
        origin: Long,
        through: Long,
    ): List<AisEvent.Message> {
        require(bytes.size >= BYTES)
        check(bytes[1].toInt() == 0) { "AIS recovery output overflow" }
        val count = bytes[0].toInt() and 255
        require(count <= MAX_RECORDS)
        if (count == 0) return emptyList()
        fun long(at: Int): Long {
            var value = 0L
            repeat(8) { value = value or ((bytes[at + it].toLong() and 255) shl (8 * it)) }
            return value
        }
        return buildList {
            repeat(count) { n ->
                val at = 2 + n * RECORD_BYTES
                val channel = bytes[at].toInt()
                val length = bytes[at + 1].toInt() and 255
                require(channel in 0..1 && length in 7..AisMessage.MAX_WIRE_BYTES)
                val observed = Math.addExact(long(at + 2), origin)
                val signal = Math.addExact(long(at + 10), Math.multiplyExact(origin, 2))
                require(
                    observed >= 0 && observed < through && signal >= 0 && signal <= observed * 2
                )
                val message =
                    AisMessage.fromWire(bytes.copyOfRange(at + 18, at + 18 + length))
                        ?: error("Native AIS recovery emitted an invalid FCS")
                add(
                    AisEvent.Message(
                        source,
                        AisChannel.entries[channel],
                        observed,
                        signal,
                        message,
                        AisParser.parse(message),
                    )
                )
            }
        }
    }
}
