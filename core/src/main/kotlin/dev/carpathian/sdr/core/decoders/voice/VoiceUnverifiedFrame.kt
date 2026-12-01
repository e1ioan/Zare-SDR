package dev.carpathian.sdr.core.decoders.voice

enum class VoiceFailedCheck {
    FEC,
    HEADER_CRC,
    PACKET_CRC,
}

/** Review bytes only. This type cannot enter the verified data/call/key API. */
class VoiceUnverifiedFrame(
    val source: VoiceSource,
    val revision: Long,
    val nativeGeneration: Long,
    val inputGeneration: Long,
    val first: VoiceDataPosition,
    val last: VoiceDataPosition,
    val check: VoiceFailedCheck,
    val slot: Int?,
    val color: Int?,
    val radio: Long?,
    val destination: Long?,
    val codingType: Int,
    raw: ByteArray,
    val reviewEpoch: Long = 0,
) {
    private val owned = raw.copyOf()

    init {
        require(raw.size in 1..1524 && first.sample >= 0 && first <= last)
        require(first.third in 0..2 && last.third in 0..2)
        require(slot == null || slot in 1..2)
    }

    internal fun withReviewEpoch(epoch: Long) =
        VoiceUnverifiedFrame(
            source,
            revision,
            nativeGeneration,
            inputGeneration,
            first,
            last,
            check,
            slot,
            color,
            radio,
            destination,
            codingType,
            owned,
            epoch,
        )

    fun copyRaw(): ByteArray = owned.copyOf()

    fun rawHex(): String = owned.joinToString("") { "%02x".format(it.toInt() and 255) }
}
