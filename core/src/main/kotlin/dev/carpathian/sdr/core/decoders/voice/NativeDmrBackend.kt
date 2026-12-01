package dev.carpathian.sdr.core.decoders.voice

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** JNI engine/arrays belong to the decoder worker, never UI/acquisition/audio callbacks. */
class NativeDmrBackend(
    private val source: VoiceSource,
    first: Long,
    ticket: Long,
    pooled: Boolean = false,
    private val externalCodec: ExternalSpeechCodec? = null,
) : VoiceBackend {
    private var handle = run {
        check(NativeDmr.dataApiVersion() == VoiceDataEvent.ABI_VERSION) { "DMR data ABI mismatch" }
        val open = if (pooled) NativeDmr::openPooled else NativeDmr::open
        open(
            source.clock.sourceId,
            source.clock.segmentId,
            source.clock.sampleRate,
            source.clock.hardwareCenterHz,
            source.channelHz,
            first,
            ticket,
        )
    }

    init {
        NativeDmr.enableCallEvents(handle)
        if (externalCodec != null) {
            check(NativeDmr.speechApiVersion() == 1)
            NativeDmr.enableSpeechUnits(handle, true)
        }
    }

    private var externalGeneration = externalCodec?.generation
    private val externalFields = if (externalCodec == null) LongArray(0) else LongArray(64 * 26)
    private val externalBits = if (externalCodec == null) ByteArray(0) else ByteArray(64 * 11)
    private val remoteTokens = mutableMapOf<Long, Long>()
    private var externalEmitted = 0L
    private var externalConcealed = 0L
    private var externalDrops = 0L
    private val speechStats = LongArray(3)

    private fun readExternal(ticket: Long, frames: MutableList<VoiceFrame>) {
        val codec = externalCodec ?: return
        val generation = codec.generation
        if (generation != externalGeneration) {
            remoteTokens.clear()
            NativeDmr.enableSpeechUnits(handle, false)
            NativeDmr.enableSpeechUnits(handle, true)
            externalGeneration = generation
        }
        val count = NativeDmr.readSpeech(handle, ticket, externalFields, externalBits)
        try {
            if (count == 0 || !codec.available) return
            val request = LongArray(count * 7)
            for (i in 0 until count) externalFields.copyInto(request, i * 7, i * 26, i * 26 + 7)
            val bits = externalBits.copyOf(count * 11)
            val response =
                try {
                    codec.process(request, bits)
                } finally {
                    bits.fill(0)
                }
            if (
                response == null || response.size != count * 163 || codec.generation != generation
            ) {
                externalGeneration = null
                remoteTokens.clear()
                externalDrops += (0 until count).count { externalFields[it * 26] == 2L }
                response?.fill(0)
                return
            }
            for (i in 0 until count) {
                val f = i * 26
                val r = i * 163
                val token = externalFields[f + 2]
                when (externalFields[f]) {
                    0L -> {
                        frames.clear()
                        remoteTokens.clear()
                    }
                    1L -> remoteTokens[token] = externalFields[f + 3]
                    3L -> remoteTokens.remove(token)
                }
                if (externalFields[f] != 2L) continue
                if (
                    response[r] != externalFields[f + 2] ||
                        response[r + 1] != externalFields[f + 3] ||
                        response[r + 2] !in 0L..3L
                )
                    continue
                remoteTokens[token] = externalFields[f + 3] + 1
                val algorithm = externalFields[f + 23].toInt()
                val keyed = externalFields[f + 15] != 0L
                val call =
                    VoiceCall(
                        slot = externalFields[f + 13].toInt(),
                        radio = externalFields[f + 17],
                        destination = externalFields[f + 18],
                        color = externalFields[f + 19].toInt(),
                        privacy =
                            if (externalFields[f + 14] != 0L) VoicePrivacy.PROTECTED
                            else VoicePrivacy.CLEAR,
                        group = externalFields[f + 21] != 0L,
                        callId = externalFields[f + 16],
                        revision = ticket,
                        inputKind =
                            VoiceInputKind.entries[externalFields[f + 20].toInt().coerceIn(0, 2)],
                        slotKnown = externalFields[f + 22] != 0L,
                        decrypted = keyed,
                        keyId =
                            externalFields[f + 24].toInt().takeIf {
                                keyed && algorithm != VoiceKeySpec.MOTOROLA_BP
                            },
                        activityId = externalFields[f + 12],
                        algorithm = algorithm.takeIf { keyed },
                        noAlgorithmHeader = externalFields[f + 25] != 0L,
                    )
                frames +=
                    VoiceFrame(
                        source,
                        externalFields[f + 9],
                        externalFields[f + 10].toInt(),
                        call,
                        externalFields[f + 11],
                        ShortArray(160) { response[r + 3 + it].toShort() },
                        concealed = response[r + 2] == 1L || response[r + 2] == 2L,
                        externalGeneration = generation,
                    )
                externalEmitted++
                if (response[r + 2] == 1L || response[r + 2] == 2L) externalConcealed++
            }
            response.fill(0)
        } finally {
            externalBits.fill(0)
        }
    }

    private val pcm = ShortArray(160)
    private val fields = LongArray(24)
    private val slots = LongArray(18)
    private val signalFields = LongArray(30)
    private val previousSignalFields = LongArray(30)
    private var lastSignalling: DmrSignalling? = null

    private fun signalling(ticket: Long): DmrSignalling? {
        if (!NativeDmr.signalStatus(handle, ticket, signalFields)) {
            lastSignalling = null
        } else if (lastSignalling == null || !signalFields.contentEquals(previousSignalFields)) {
            lastSignalling = DmrSignalling.fromNative(signalFields)
            signalFields.copyInto(previousSignalFields)
        }
        return lastSignalling
    }

    private val counters = LongArray(13)
    private val eventFields = LongArray(18)
    private val cryptoFields = LongArray(8)
    private val dataFields = LongArray(28)
    private val dataText = ByteArray(VoiceDataEvent.MAX_TEXT_BYTES)
    private val dataCounters = LongArray(18)

    override fun configure(options: VoiceOptions) {
        NativeDmr.setIgnorePrivacyMute(handle, options.ignorePrivacyMute)
        setShowUnverifiedFrames(options.showUnverifiedFrames)
    }

    private var reviewEnabled = false

    override fun setShowUnverifiedFrames(value: Boolean) {
        if (value != reviewEnabled) {
            NativeDmr.showUnverified(handle, value)
            reviewEnabled = value
        }
    }

    override fun configureAes(keyId: Int, key: ByteArray) {
        require(keyId in 0..255 && key.size == 32)
        NativeDmr.setAesKey(handle, keyId, key)
    }

    override fun configureKey(algorithm: Int, keyId: Int, key: ByteArray) {
        require(
            VoiceKeySpec.keyBytes(algorithm) > 0 &&
                key.size == VoiceKeySpec.keyBytes(algorithm) &&
                keyId in 0..255
        )
        NativeDmr.setKey(handle, algorithm, keyId, key)
    }

    override fun process(iq: ByteArray, bytes: Int, first: Long, ticket: Long): VoiceBatch {
        check(handle != 0L)
        check(NativeDmr.process(handle, iq, bytes, first, ticket))
        return readBatch(ticket)
    }

    fun processPcm(
        pcm: ShortArray,
        count: Int,
        firstPcm: Long,
        first: Long,
        through: Long,
        ticket: Long,
    ): VoiceBatch {
        check(
            handle != 0L &&
                NativeDmr.processPcm(handle, pcm, count, firstPcm, first, through, ticket)
        ) {
            "DMR pooled PCM discontinuity"
        }
        return readBatch(ticket)
    }

    private fun readBatch(ticket: Long): VoiceBatch {
        val frames = ArrayList<VoiceFrame>()
        while (NativeDmr.read(handle, ticket, pcm, fields)) {
            val call =
                VoiceCall(
                    fields[4].toInt(),
                    fields[5],
                    fields[6],
                    fields[7].toInt(),
                    if (fields[14] == 1L) VoicePrivacy.PROTECTED else VoicePrivacy.CLEAR,
                    fields[8] != 0L,
                    fields[2],
                    ticket,
                    VoiceInputKind.entries[fields[16].toInt().coerceIn(0, 2)],
                    fields[17] != 0L,
                    fields[19] != 0L,
                    fields[20]
                        .takeIf { it >= 0 && fields[22] != VoiceKeySpec.MOTOROLA_BP.toLong() }
                        ?.toInt(),
                    fields[21],
                    fields[22].takeIf { it >= 0 }?.toInt(),
                    fields[23] != 0L,
                )
            frames.add(
                VoiceFrame(
                    source,
                    fields[0],
                    fields[1].toInt(),
                    call,
                    fields[3],
                    pcm,
                    fields[9] != 0L,
                    fields[15] != 0L,
                )
            )
        }
        val crypto = readCrypto()
        readExternal(ticket, frames)
        NativeDmr.status(handle, slots)
        val states =
            (0..1).map { i ->
                val p = i * 7
                val valid = slots[p] != 0L
                VoiceCall(
                    i + 1,
                    if (valid) slots[p + 2] else null,
                    if (valid) slots[p + 3] else null,
                    slots[p + 4].takeIf { it >= 0 }?.toInt(),
                    when (slots[p + 1]) {
                        0L -> VoicePrivacy.CLEAR
                        1L -> VoicePrivacy.PROTECTED
                        else -> VoicePrivacy.UNKNOWN
                    },
                    if (valid) slots[p + 5] != 0L else null,
                    slots[p + 6],
                    ticket,
                    VoiceInputKind.entries[slots[14 + i * 2].toInt().coerceIn(0, 2)],
                    slots[15 + i * 2] != 0L,
                    noAlgorithmHeader =
                        crypto[i].state == VoiceCryptoState.PRIVACY_NO_ALGORITHM_HEADER,
                )
            }
        NativeDmr.diagnostics(handle, counters)
        if (externalCodec != null) NativeDmr.speechStats(handle, speechStats)
        val data = readData(ticket)
        NativeDmr.dataDiagnostics(handle, dataCounters)
        return VoiceBatch(
            frames,
            states,
            VoiceDecoderStats(
                counters[0],
                counters[1],
                counters[2] + externalEmitted,
                counters[3] + externalConcealed,
                counters[4],
                counters[5],
                counters[6],
                counters[7] + externalDrops + speechStats[2],
                counters[9],
                counters[10],
                counters[11],
                counters[12],
            ),
            counters[8],
            readEvents(ticket),
            crypto,
            data,
            VoiceDataStats(
                dataCounters[0],
                dataCounters[1],
                dataCounters[2],
                dataCounters[3],
                dataCounters[4],
                dataCounters[5],
                dataCounters[6],
                dataCounters[7],
                dataCounters[8],
                dataCounters[9],
                dataCounters[10],
                dataCounters[11],
                dataCounters[12],
                dataCounters[13],
                dataCounters[14],
                dataCounters[15],
            ),
            dataCounters[16],
            unverified = readUnverified(ticket),
            signalling = signalling(ticket),
        )
    }

    private fun readUnverified(ticket: Long): List<VoiceUnverifiedFrame> {
        val result = ArrayList<VoiceUnverifiedFrame>()
        while (NativeDmr.readUnverified(handle, ticket, dataFields, dataText)) {
            val f = dataFields
            check(f[0] == VoiceDataEvent.ABI_VERSION.toLong() && f[1] == 4L && f[24] == ticket)
            check(f[4] in 7L..9L && f[27] in 1L..1524L)
            result +=
                VoiceUnverifiedFrame(
                    source,
                    ticket,
                    f[25],
                    f[26],
                    VoiceDataPosition(f[5], f[6].toInt()),
                    VoiceDataPosition(f[7], f[8].toInt()),
                    VoiceFailedCheck.entries[(f[4] - 7).toInt()],
                    f[12].takeIf { it in 1L..2L }?.toInt(),
                    f[13].takeIf { it in 0L..15L }?.toInt(),
                    f[9].takeIf { f[11] != 0L },
                    f[10].takeIf { f[11] != 0L },
                    f[16].toInt(),
                    dataText.copyOf(f[27].toInt()),
                )
        }
        return result
    }

    private fun readData(ticket: Long): List<VoiceDataEvent> {
        val result = ArrayList<VoiceDataEvent>()
        while (NativeDmr.readData(handle, ticket, dataFields, dataText)) {
            val f = dataFields
            check(f[0] == VoiceDataEvent.ABI_VERSION.toLong() && f[24] == ticket)
            check(f[27] in 0..VoiceDataEvent.MAX_TEXT_BYTES.toLong())
            // Standard UTF-8 and strict conversion; JNI NewStringUTF would corrupt non-BMP text.
            val text =
                if (
                    f[1] == VoiceDataKind.PACKET.ordinal.toLong() ||
                        f[1] == VoiceDataKind.MESSAGE.ordinal.toLong() ||
                        f[1] == VoiceDataKind.LOCATION_REPORT.ordinal.toLong()
                )
                    Charsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(dataText, 0, f[27].toInt()))
                        .toString()
                else {
                    check(f[27] == 0L)
                    null
                }
            val isLocation = f[1] == VoiceDataKind.LOCATION_REPORT.ordinal.toLong()
            val location =
                if (f[2] == VoicePrivacy.CLEAR.ordinal.toLong())
                    DmrReceivedCoordinates.parse(text ?: "", f[18].toInt())
                else null
            result.add(
                VoiceDataEvent(
                    if (isLocation && location == null) VoiceDataKind.PACKET
                    else VoiceDataKind.entries[f[1].toInt()],
                    source,
                    ticket,
                    f[25],
                    f[26],
                    VoiceDataPosition(f[5], f[6].toInt()),
                    VoiceDataPosition(f[7], f[8].toInt()),
                    f[9].takeIf { f[11] != 0L },
                    f[10].takeIf { f[11] != 0L },
                    f[12].takeIf { it >= 0 }?.toInt(),
                    f[13].takeIf { it >= 0 }?.toInt(),
                    VoiceInputKind.entries[f[14].toInt()],
                    (f[15] != 0L).takeIf { f[11] != 0L },
                    f[16].takeIf { it >= 0 }?.toInt(),
                    f[17].takeIf { it >= 0 }?.toInt(),
                    VoiceDataFormat.entries[f[3].toInt()],
                    VoicePrivacy.entries[f[2].toInt()],
                    if (isLocation && location == null) VoiceDataReason.APPLICATION
                    else VoiceDataReason.entries[f[4].toInt()],
                    f[18].toInt(),
                    f[19] != 0L,
                    f[20].takeIf { it >= 0 }?.toInt(),
                    f[21].takeIf { it >= 0 }?.toInt(),
                    if (location != null) location.reportedUtcMillis
                    else f[23].takeIf { f[22] != 0L },
                    text,
                    location = location,
                )
            )
            // At most 32 cached JNI + 32 native IQ events; no unbounded bridge allocation.
            check(result.size <= 64) { "DMR data batch bound" }
        }
        return result
    }

    private fun readEvents(ticket: Long): List<VoiceCallEvent> {
        val out = ArrayList<VoiceCallEvent>()
        while (NativeDmr.readEvent(handle, ticket, eventFields)) {
            val f = eventFields
            val call =
                VoiceCall(
                    f[5].toInt(),
                    f[6],
                    f[7],
                    f[8].toInt(),
                    if (f[9] == 1L) VoicePrivacy.PROTECTED else VoicePrivacy.CLEAR,
                    f[10] != 0L,
                    revision = ticket,
                    inputKind = VoiceInputKind.entries[f[11].toInt()],
                    slotKnown = f[12] != 0L,
                    decrypted = f[13] != 0L,
                    keyId =
                        f[14]
                            .takeIf { it >= 0 && f[16] != VoiceKeySpec.MOTOROLA_BP.toLong() }
                            ?.toInt(),
                    activityId = f[4],
                    algorithm = f[16].takeIf { it >= 0 }?.toInt(),
                    noAlgorithmHeader = f[17] != 0L,
                )
            out.add(
                VoiceCallEvent(
                    VoiceCallEventKind.entries[f[0].toInt()],
                    VoiceCallEventReason.entries[f[1].toInt()],
                    source,
                    f[2],
                    f[3].toInt(),
                    call,
                )
            )
        }
        return out
    }

    private fun readCrypto(): List<VoiceCryptoStatus> {
        NativeDmr.cryptoStatus(handle, cryptoFields)
        return (0..1).map { s ->
            val p = s * 4
            VoiceCryptoStatus(
                s + 1,
                cryptoFields[p].takeIf { it >= 0 }?.toInt(),
                cryptoFields[p + 1].takeIf { it >= 0 }?.toInt(),
                cryptoFields[p + 2].takeIf { it >= 0 }?.toInt(),
                VoiceCryptoState.entries[cryptoFields[p + 3].toInt()],
            )
        }
    }

    override fun finishEvents(ticket: Long): List<VoiceCallEvent> {
        finish(ticket)
        return if (handle != 0L) readEvents(ticket) else emptyList()
    }

    override fun finishBatch(ticket: Long): VoiceBatch {
        check(handle != 0L)
        finish(ticket)
        return readBatch(ticket)
    }

    override fun finish(ticket: Long) {
        if (handle != 0L) NativeDmr.finish(handle, ticket)
    }

    override fun close() {
        if (handle != 0L) {
            val codec = externalCodec
            if (
                codec != null &&
                    codec.available &&
                    codec.generation == externalGeneration &&
                    remoteTokens.isNotEmpty()
            ) {
                val request = LongArray(remoteTokens.size * 7)
                remoteTokens.entries.forEachIndexed { i, (token, ordinal) ->
                    request[i * 7] = 3
                    request[i * 7 + 1] = 1
                    request[i * 7 + 2] = token
                    request[i * 7 + 3] = ordinal
                }
                codec.process(request, ByteArray(remoteTokens.size * 11))?.fill(0)
            }
            remoteTokens.clear()
            NativeDmr.close(handle)
            handle = 0
        }
    }
}

object NativeDmr {
    init {
        System.loadLibrary("sdr_dmr")
    }

    external fun signalStatus(handle: Long, ticket: Long, fields: LongArray): Boolean

    external fun dataApiVersion(): Int

    external fun speechApiVersion(): Int

    external fun enableSpeechUnits(handle: Long, enabled: Boolean)

    external fun readSpeech(handle: Long, ticket: Long, fields: LongArray, bits: ByteArray): Int

    external fun speechStats(handle: Long, fields: LongArray)

    external fun showUnverified(handle: Long, enabled: Boolean)

    external fun readUnverified(
        handle: Long,
        ticket: Long,
        fields: LongArray,
        bytes: ByteArray,
    ): Boolean

    external fun readData(handle: Long, ticket: Long, fields: LongArray, text: ByteArray): Boolean

    external fun dataDiagnostics(handle: Long, fields: LongArray)

    external fun open(
        id: String,
        segment: String,
        rate: Int,
        center: Long,
        channel: Long,
        first: Long,
        ticket: Long,
    ): Long

    external fun openPooled(
        id: String,
        segment: String,
        rate: Int,
        center: Long,
        channel: Long,
        origin: Long,
        ticket: Long,
    ): Long

    external fun processPcm(
        handle: Long,
        pcm: ShortArray,
        count: Int,
        firstPcm: Long,
        inputFirst: Long,
        inputThrough: Long,
        ticket: Long,
    ): Boolean

    external fun enableCallEvents(handle: Long)

    external fun readEvent(handle: Long, ticket: Long, fields: LongArray): Boolean

    external fun cryptoStatus(handle: Long, fields: LongArray)

    external fun setIgnorePrivacyMute(handle: Long, enabled: Boolean)

    external fun setAesKey(handle: Long, keyId: Int, key: ByteArray)

    external fun setKey(handle: Long, algorithm: Int, keyId: Int, key: ByteArray)

    external fun process(
        handle: Long,
        iq: ByteArray,
        bytes: Int,
        first: Long,
        ticket: Long,
    ): Boolean

    external fun read(handle: Long, ticket: Long, pcm: ShortArray, fields: LongArray): Boolean

    external fun status(handle: Long, fields: LongArray)

    external fun diagnostics(handle: Long, fields: LongArray)

    external fun finish(handle: Long, ticket: Long)

    external fun close(handle: Long)
}
