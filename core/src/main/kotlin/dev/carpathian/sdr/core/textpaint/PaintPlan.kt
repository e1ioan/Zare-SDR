package dev.carpathian.sdr.core.textpaint

import kotlin.math.*

enum class PaintTarget(val title: String) {
    WAV("Audio WAV"),
    RF("RF test IQ"),
    NFM("NFM test IQ");

    val rate
        get() = if (this == WAV) AUDIO_RATE else IQ_RATE

    fun preset(script: Boolean) =
        when (this) {
            RF -> if (script) PaintSpec.RF_SCRIPT else PaintSpec.RF_BLOCK
            else -> if (script) PaintSpec.AUDIO_SCRIPT else PaintSpec.AUDIO_BLOCK
        }
}

const val AUDIO_RATE = 48_000
const val IQ_RATE = 1_024_000

/** A portable first-piece view, expressed in the original file's sample clock. */
data class PaintHint(val target: PaintTarget, val first: Long, val length: Int, val widthHz: Int) {
    fun encode() = "1/${target.name}/$first/$length/$widthHz"

    companion object {
        fun parse(value: String?): PaintHint? {
            val fields = value?.takeIf { it.length <= 80 }?.split('/') ?: return null
            if (fields.size != 5 || fields[0] != "1") return null
            val target = PaintTarget.entries.find { it.name == fields[1] } ?: return null
            val start =
                fields[2].toLongOrNull()?.takeIf { it in 0..IQ_RATE.toLong() } ?: return null
            val length = fields[3].toIntOrNull()?.takeIf { it in 1..2 * target.rate } ?: return null
            val width = fields[4].toIntOrNull()?.takeIf { it in 2500..40000 } ?: return null
            return PaintHint(target, start, length, width)
        }
    }
}

class PaintPlan(
    bitmap: TextBitmap,
    val target: PaintTarget,
    val spec: PaintSpec,
    val seconds: Int = 15,
) {
    val pieces = bitmap.split(spec.maxColumns)
    val paintRate = if (target == PaintTarget.RF) IQ_RATE else AUDIO_RATE
    val lengths = pieces.map { (spec.durationMs(it.columns + 2) * paintRate / 1000).roundToInt() }
    val gap = (paintRate * if (target == PaintTarget.WAV) .8 else .4).roundToInt()
    val lead = if (target == PaintTarget.WAV) gap else 0
    val slots = lengths.map { if (target == PaintTarget.RF) gap else it + gap }
    val cycle = slots.sum()
    val minimumFrames = if (pieces.isEmpty()) 0 else lead + cycle - slots.last() + lengths.last()
    val minimumSeconds = ceil(minimumFrames.toDouble() / paintRate).toInt()
    val frames = if (target == PaintTarget.WAV) lead + 3L * cycle else seconds.toLong() * IQ_RATE
    val payloadBytes = frames * 2
    val estimatedBytes = payloadBytes + if (target == PaintTarget.WAV) 140 else 4096
    val hint: PaintHint

    init {
        require(seconds in 2..60)
        require(pieces.isNotEmpty()) { "Text has no visible strokes." }
        require(bitmap.rows == spec.rows)
        val hi = spec.rowHz(0, bitmap.rows)
        val lo = spec.rowHz(bitmap.rows - 1, bitmap.rows)
        require(
            if (target == PaintTarget.RF)
                max(abs(hi), abs(lo)) < paintRate * .4 && lengths.all { it <= gap }
            else lo >= 100 && hi <= paintRate * .45
        ) {
            "Painted rows exceed the usable band."
        }
        hint =
            PaintHint(
                target,
                lead.toLong(),
                (lengths.first().toDouble() * target.rate / paintRate).roundToInt(),
                if (target == PaintTarget.RF) 18000 else 16000,
            )
    }

    internal data class Burst(val piece: Int, val start: Long, val length: Int)

    internal fun timeline(): List<Burst> = buildList {
        var start = lead.toLong()
        var piece = 0
        val end = frames * paintRate / target.rate
        while (start + lengths[piece] <= end) {
            add(Burst(piece, start, lengths[piece]))
            start += slots[piece]
            piece = (piece + 1) % pieces.size
        }
    }

    fun validate() {
        if (target != PaintTarget.WAV)
            require(seconds >= minimumSeconds) {
                if (minimumSeconds > 60) "Shorten the text. It needs $minimumSeconds seconds."
                else "Choose at least $minimumSeconds seconds for every piece."
            }
    }
}
