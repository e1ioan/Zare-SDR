package dev.carpathian.sdr.core.decoders.voice

import dev.carpathian.sdr.core.decoders.IqClock

/** Additive v9 voice/data contract. Existing PCM/packet/IQ packet APIs are unchanged. */
data class VoiceSource(val clock: IqClock, val channelHz: Long) {
    init {
        require(dev.carpathian.sdr.core.ProcessingRates.coarse(clock.sampleRate))
        require(
            channelHz > 0 &&
                kotlin.math.abs(channelHz - clock.hardwareCenterHz) <= clock.sampleRate / 2 - 8000
        )
    }
}

enum class VoicePrivacy {
    UNKNOWN,
    CLEAR,
    PROTECTED,
}

data class VoiceOptions(
    val slot: Int = 0,
    val color: Int = -1,
    val target: Long = 0,
    val ignorePrivacyMute: Boolean = false,
    /** Compatibility only; the enclosing packet CRC now controls admission. */
    val allowInvalidNmeaChecksum: Boolean = false,
    val showUnverifiedFrames: Boolean = false,
) {
    init {
        require(slot in 0..2 && color in -1..15 && target in 0..16777215)
    }
}

enum class VoiceInputKind {
    REPEATER,
    MOBILE,
    DIRECT,
}

data class VoiceCall(
    val slot: Int,
    val radio: Long?,
    val destination: Long?,
    val color: Int?,
    val privacy: VoicePrivacy,
    val group: Boolean?,
    val callId: Long = 0,
    val revision: Long = 0,
    val inputKind: VoiceInputKind = VoiceInputKind.REPEATER,
    val slotKnown: Boolean = true,
    val decrypted: Boolean = false,
    val keyId: Int? = null,
    /** Lifecycle identity, separate from codec predictor callId. Zero = unavailable. */
    val activityId: Long = 0,
    val algorithm: Int? = if (decrypted) VoiceKeySpec.AES_256 else null,
    val noAlgorithmHeader: Boolean = false,
) {
    val bpKeyApplied: Boolean
        get() = decrypted && algorithm == VoiceKeySpec.MOTOROLA_BP
}

/** Owns PCM; accessors copy. Position is an original IQ observation coordinate, not codec start. */
class VoiceFrame(
    val source: VoiceSource,
    val sample: Long,
    val third: Int,
    val call: VoiceCall,
    val pcmIndex: Long,
    pcm: ShortArray,
    val concealed: Boolean = false,
    val privacyOverride: Boolean = false,
    val externalGeneration: Long? = null,
) {
    private val owned = pcm.copyOf()

    init {
        require(
            sample >= 0 &&
                third in 0..2 &&
                pcmIndex >= 0 &&
                pcm.size == 160 &&
                (!call.decrypted ||
                    (call.privacy == VoicePrivacy.PROTECTED &&
                        VoiceKeySpec.keyBytes(call.algorithm ?: -1) > 0 &&
                        (if (call.bpKeyApplied) call.noAlgorithmHeader && call.keyId == null
                        else call.keyId in 0..255))) &&
                (call.privacy == VoicePrivacy.CLEAR ||
                    (call.privacy == VoicePrivacy.PROTECTED && (privacyOverride || call.decrypted)))
        )
    }

    fun copyPcm() = owned.copyOf()
}

/** Enhanced profiles use PI identifiers. Motorola BP is a local receive profile. */
data class VoiceKeySpec(val algorithm: Int, val keyId: Int, val channelHz: Long) {
    companion object {
        // Outside the on-air PI byte range. Its stored key ID is always zero.
        const val MOTOROLA_BP = 0x100
        const val ARC4 = 0x21
        const val AES_128 = 0x24
        const val AES_256 = 0x25

        fun keyBytes(algorithm: Int): Int =
            when (algorithm) {
                MOTOROLA_BP -> 2
                ARC4 -> 5
                AES_128 -> 16
                AES_256 -> 32
                else -> 0
            }

        fun label(algorithm: Int?): String =
            when (algorithm) {
                MOTOROLA_BP -> "Motorola Basic Privacy"
                ARC4 -> "ARC4"
                AES_128 -> "AES-128"
                AES_256 -> "AES-256"
                else -> "Unknown algorithm"
            }
    }
}

enum class VoiceKeyLoadState {
    EMPTY,
    LOADED,
    UNSUPPORTED_ALGORITHM,
    INVALID_ARGUMENT,
}

data class VoiceKeyStatus(
    val state: VoiceKeyLoadState = VoiceKeyLoadState.EMPTY,
    val spec: VoiceKeySpec? = null,
)

enum class VoiceCryptoState {
    WAITING_HEADER,
    MISSING_KEY,
    KEY_ID_MISMATCH,
    UNSUPPORTED_ALGORITHM,
    READY,
    LOST_SYNC,
    ALGORITHM_MISMATCH,
    PRIVACY_NO_ALGORITHM_HEADER,
}

data class VoiceCryptoStatus(
    val slot: Int,
    val algorithm: Int?,
    val manufacturer: Int?,
    val keyId: Int?,
    val state: VoiceCryptoState,
)

enum class VoiceCallEventKind {
    START,
    UPDATE,
    END,
}

enum class VoiceCallEventReason {
    VALIDATED_VOICE,
    TERMINATOR,
    TIMEOUT,
    REPLACED,
    INPUT_CHANGED,
    END_OF_INPUT,
    RESET,
    SOURCE_CHANGED,
    SOURCE_STOPPED,
    KEY_CHANGED,
    DISABLED,
    CLOSED,
    INPUT_GAP,
    INPUT_OVERFLOW,
    FAILURE,
}

/**
 * sample + third/3 is an original complex-IQ observation coordinate, NOT exact PTT time. Host
 * boundaries use the last published exclusive input end, indicated by boundaryExclusive. Metadata
 * events include both slots regardless of speaker filters/mute/key availability.
 */
data class VoiceCallEvent(
    val kind: VoiceCallEventKind,
    val reason: VoiceCallEventReason,
    val source: VoiceSource,
    val sample: Long,
    val third: Int,
    val call: VoiceCall,
    val boundaryExclusive: Boolean = false,
    val sequence: Long = 0,
)

/**
 * Single consumer journal. lostEvents is cumulative; reconcile active after any sequence gap.
 * active holds each activity's last published event, bounded to two slots.
 */
data class VoiceCallEventBatch(
    val events: List<VoiceCallEvent>,
    val lostEvents: Long,
    val active: List<VoiceCallEvent>,
)

data class VoiceDecoderStats(
    val received: Long = 0,
    val suppressed: Long = 0,
    val emitted: Long = 0,
    val concealed: Long = 0,
    val crcFailures: Long = 0,
    val signalingFailures: Long = 0,
    val callStarts: Long = 0,
    val outputDrops: Long = 0,
    val privacyHeaders: Long = 0,
    val privacyFailures: Long = 0,
    val decrypted: Long = 0,
    val cryptoWithheld: Long = 0,
)

data class VoiceBatch(
    val frames: List<VoiceFrame>,
    val slots: List<VoiceCall>,
    val diagnostics: VoiceDecoderStats? = null,
    val inputGeneration: Long? = null,
    val events: List<VoiceCallEvent> = emptyList(),
    val crypto: List<VoiceCryptoStatus> = emptyList(),
    val data: List<VoiceDataEvent> = emptyList(),
    val dataDiagnostics: VoiceDataStats? = null,
    val dataGeneration: Long? = null,
    val unverified: List<VoiceUnverifiedFrame> = emptyList(),
    val reviewEpoch: Long? = null,
    val signalling: DmrSignalling? = null,
)

/** Called exclusively on one decoder thread. Backend never owns playback or an input device. */
interface VoiceBackend : AutoCloseable {
    fun configure(options: VoiceOptions) {}

    fun setShowUnverifiedFrames(value: Boolean) {}

    /** Temporary owned copy; implementation must not retain it. */
    fun configureAes(keyId: Int, key: ByteArray) {}

    /** Explicit algorithm; the legacy adapter must never interpret AES128 as AES256. */
    fun configureKey(algorithm: Int, keyId: Int, key: ByteArray) {
        require(algorithm == VoiceKeySpec.AES_256) { "Backend does not support this algorithm" }
        configureAes(keyId, key)
    }

    fun process(iq: ByteArray, bytes: Int, first: Long, ticket: Long): VoiceBatch

    fun finish(ticket: Long)

    /** Drain terminal metadata after finish without generating extra IQ/silence. */
    fun finishEvents(ticket: Long): List<VoiceCallEvent> {
        finish(ticket)
        return emptyList()
    }

    /** Finish exactly once and drain both independent outputs, with final counters. */
    fun finishBatch(ticket: Long): VoiceBatch =
        VoiceBatch(emptyList(), emptyList(), events = finishEvents(ticket))
}

data class VoiceControl(
    val enabled: Boolean,
    val audioEpoch: Long,
    val finished: Boolean,
    val failure: String?,
)

data class VoiceDelivery(val epoch: Long, val frame: VoiceFrame)

/** Last PUBLISHED backend counters at retirement, not a live source or resumable decoder. */
data class VoiceRetiredSegment(
    val revision: Long,
    val source: VoiceSource,
    val observedThroughComplexSample: Long,
    val reason: String,
    val diagnostics: VoiceDecoderStats,
)

data class VoiceSnapshot(
    val enabled: Boolean,
    val revision: Long,
    val audioEpoch: Long,
    val status: String,
    val options: VoiceOptions,
    val slots: List<VoiceCall>,
    val history: List<VoiceCall>,
    val offered: Long,
    val accepted: Long,
    val overflow: Long,
    val stale: Long,
    val gaps: Long,
    val audioDrops: Long,
    val queued: Int,
    val highWater: Int,
    val wallNanos: Long,
    val cpuNanos: Long,
    val inputNanos: Long,
    val finished: Boolean,
    val failure: String?,
    val diagnostics: VoiceDecoderStats = VoiceDecoderStats(),
    val source: VoiceSource? = null,
    val nextComplexSample: Long? = null,
    val observedDiagnostics: VoiceDecoderStats = VoiceDecoderStats(),
    val retiredSegment: VoiceRetiredSegment? = null,
    val discardedIqBlocks: Long = 0,
    val discardedIqComplex: Long = 0,
    val aesKeyId: Int? = null,
    val aesChannelHz: Long? = null,
    val keyStatus: VoiceKeyStatus = VoiceKeyStatus(),
    val crypto: List<VoiceCryptoStatus> = emptyList(),
    val callEventDrops: Long = 0,
    val data: VoiceDataSnapshot = VoiceDataSnapshot(),
    val signalling: DmrSignalling? = null,
    val signalHistory: List<DmrSignalRecord> = emptyList(),
)
