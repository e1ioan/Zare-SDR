package dev.carpathian.sdr.core.decoders.voice

/** Receive-only control-plane observations in the current source epoch. */
sealed interface DmrSignalObservation {
    val last: VoiceDataPosition
}

data class DmrIdleObservation(
    val color: Int,
    val slotMask: Int,
    val slot1Bursts: Long,
    val slot2Bursts: Long,
    val first: VoiceDataPosition,
    override val last: VoiceDataPosition,
) : DmrSignalObservation

data class DmrShortControl(val count: Long, val value: Int, override val last: VoiceDataPosition) :
    DmrSignalObservation

data class DmrPreamble(
    val dataFollows: Boolean,
    val group: Boolean,
    val blocks: Int,
    val target: Int,
    val source: Int,
)

data class DmrControlBlock(
    val count: Long,
    val slot: Int?,
    val color: Int,
    val input: VoiceInputKind,
    override val last: VoiceDataPosition,
    val hex: String,
) : DmrSignalObservation {
    val opcode
        get() = hex.take(2).toInt(16) and 63

    val protectedBlock
        get() = hex.take(2).toInt(16) and 64 != 0

    val featureId
        get() = hex.substring(2, 4).toInt(16)

    val preamble: DmrPreamble?
        get() {
            if (protectedBlock || featureId != 0 || opcode != 61) return null
            val flags = hex.substring(4, 6).toInt(16)
            if (flags and 63 != 0) return null
            return DmrPreamble(
                flags and 128 != 0,
                flags and 64 != 0,
                hex.substring(6, 8).toInt(16),
                hex.substring(8, 14).toInt(16),
                hex.substring(14, 20).toInt(16),
            )
        }
}

data class DmrSignalling(
    val idle: DmrIdleObservation?,
    val shortLc: DmrShortControl?,
    val control: DmrControlBlock?,
) {
    internal companion object {
        // NativeDmr.signalStatus. Absent fields are gated by colour or observation count.
        fun fromNative(f: LongArray): DmrSignalling {
            fun position(i: Int) = VoiceDataPosition(f[i], f[i + 1].toInt())
            val idle =
                if (f[0] >= 0)
                    DmrIdleObservation(
                        f[0].toInt(),
                        f[1].toInt(),
                        f[2],
                        f[3],
                        position(4),
                        position(6),
                    )
                else null
            val lc = if (f[8] > 0) DmrShortControl(f[8], f[9].toInt(), position(10)) else null
            val control =
                if (f[12] > 0)
                    DmrControlBlock(
                        f[12],
                        f[13].toInt().takeIf { it in 1..2 },
                        f[14].toInt(),
                        VoiceInputKind.entries[f[15].toInt()],
                        position(16),
                        buildString(24) {
                            for (i in 18..29) append(f[i].toString(16).padStart(2, '0'))
                        },
                    )
                else null
            return DmrSignalling(idle, lc, control)
        }
    }
}

data class DmrSignalRecord(
    val first: VoiceDataPosition,
    val observation: DmrSignalObservation,
    val repetitions: Long,
)

/** Single source revision, at most 32 groups. Idle and CACH may be interleaved. */
internal class DmrSignalHistory {
    private val rows = ArrayDeque<DmrSignalRecord>()
    var latest: DmrSignalling? = null
        private set

    val hasRecords
        get() = rows.isNotEmpty()

    fun endInputForm() {
        latest = null
    }

    fun clear() {
        rows.clear()
        endInputForm()
    }

    fun observe(signal: DmrSignalling?, rate: Int) {
        val old = latest
        if (signal === old) return
        latest = signal
        if (signal == null) return
        signal.idle
            ?.takeIf { it != old?.idle }
            ?.let { idle ->
                val index = rows.indexOfLast { it.observation is DmrIdleObservation }
                if (index >= 0 && rows[index].first == idle.first) rows.removeAt(index)
                add(DmrSignalRecord(idle.first, idle, idle.slot1Bursts + idle.slot2Bursts))
            }
        signal.shortLc
            ?.takeIf { it != old?.shortLc }
            ?.let { lc ->
                addControl(lc, rate) {
                    old?.shortLc != null && it is DmrShortControl && it.value == lc.value
                }
            }
        signal.control
            ?.takeIf { it != old?.control }
            ?.let { block ->
                addControl(block, rate) {
                    old?.control != null &&
                        it is DmrControlBlock &&
                        it.hex == block.hex &&
                        it.slot == block.slot &&
                        it.color == block.color &&
                        it.input == block.input
                }
            }
    }

    private fun addControl(
        observation: DmrSignalObservation,
        rate: Int,
        same: (DmrSignalObservation) -> Boolean,
    ) {
        val index = rows.indexOfLast { it.observation::class == observation::class }
        val prior = rows.getOrNull(index)
        if (
            prior != null &&
                same(prior.observation) &&
                observation.last.sample - prior.observation.last.sample in 0L..rate / 4L
        ) {
            rows.removeAt(index)
            add(prior.copy(observation = observation, repetitions = prior.repetitions + 1))
        } else add(DmrSignalRecord(observation.last, observation, 1))
    }

    private fun add(record: DmrSignalRecord) {
        if (rows.size == 32) rows.removeFirst()
        rows.addLast(record)
    }

    fun snapshot(): List<DmrSignalRecord> = rows.reversed()
}
