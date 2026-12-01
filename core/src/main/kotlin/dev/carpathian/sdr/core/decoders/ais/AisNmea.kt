package dev.carpathian.sdr.core.decoders.ais

/**
 * Export ONLY. Radio HDLC framing and NMEA transport fragmentation are separate. Caller chooses
 * 0..9 sequence for multi-sentence export and serializes exports. Locally received channel and
 * provenance live in the associated AisEvent.
 */
object AisNmea {
    fun sentences(message: AisMessage, channel: AisChannel, sequence: Int): List<String> {
        require(sequence in 0..9)
        val fill = (6 - message.bitLength % 6) % 6
        val armored = buildString {
            for (start in 0 until message.bitLength step 6) {
                var v = 0
                repeat(6) { i ->
                    v = v shl 1
                    if (start + i < message.bitLength) v = v or message.unsigned(start + i, 1)
                }
                append((v + 48 + if (v >= 40) 8 else 0).toChar())
            }
        }
        val chunks = armored.chunked(60)
        return chunks.mapIndexed { i, payload ->
            val body =
                "AIVDM,${chunks.size},${i+1},${if(chunks.size>1)sequence.toString() else ""},${channel.nmea},$payload,${if(i==chunks.lastIndex)fill else 0}"
            val checksum = body.fold(0) { n, c -> n xor c.code }
            "!$body*" + checksum.toString(16).uppercase().padStart(2, '0')
        }
    }
}
