package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.voice.*

private fun hex(value: Int, width: Int = 2) = value.toString(16).uppercase().padStart(width, '0')

// Sustained idle fill on both slots can also occur during a repeater hang time.
internal val DmrIdleObservation.possibleBeacon: Boolean
    get() =
        slotMask == 3 &&
            minOf(slot1Bursts, slot2Bursts) >= 8 &&
            minOf(slot1Bursts, slot2Bursts) >= maxOf(slot1Bursts, slot2Bursts) - 2

internal fun DmrControlBlock.description(): String {
    val name =
        if (protectedBlock) "Protected CSBK"
        else if (featureId != 0) "CSBK"
        else
            when (opcode) {
                4 -> "Private voice request"
                5 -> "Private voice response"
                7 -> "Channel timing"
                38 -> "Negative acknowledgement"
                56 -> "Base-station activation"
                61 -> "Preamble"
                else -> "CSBK"
            }
    return "$name · opcode 0x${hex(opcode)} · FID 0x${hex(featureId)}"
}

internal fun dmrSignalHeadline(state: VoiceSnapshot, callActive: Boolean): String? {
    if (!state.enabled || state.failure != null || callActive) return null
    val signals = state.signalling ?: return null
    val rate = state.source?.clock?.sampleRate ?: return null
    val end = state.nextComplexSample ?: return null
    val idle = signals.idle
    val control = signals.control
    if (control != null && (idle == null || control.last > idle.last)) {
        return "Last control · ${control.description()}"
    }
    if (idle == null)
        return signals.shortLc?.let { "Last repeater signaling · ${it.description()}" }
    val recent = !state.finished && end - idle.last.sample in 0L..rate / 5L
    val prefix = if (recent) "Repeater active" else "Last heard"
    val slots =
        when (idle.slotMask) {
            3 -> "both slots idle"
            2 -> "TS2 idle"
            else -> "TS1 idle"
        }
    return "$prefix · CC${idle.color} · $slots"
}

internal fun DmrControlBlock.fields(): String {
    val route = "CC$color · ${slot?.let { "TS$it" } ?: "slot unknown"}"
    val p = preamble ?: return route
    return "$route · Radio ${p.source} → ${if (p.group) "TG" else "radio"} ${p.target} · ${if (p.dataFollows) "data" else "CSBK"} follows · ${p.blocks} blocks"
}

private fun activity(id: Int): String =
    when (id) {
        0 -> "idle"
        2 -> "group control"
        3 -> "individual control"
        8 -> "group voice"
        9 -> "individual voice"
        10 -> "individual data"
        11 -> "group data"
        12 -> "emergency group voice"
        13 -> "emergency individual voice"
        else -> "reserved 0x${hex(id,1)}"
    }

internal fun DmrShortControl.description(): String =
    when {
        value == 0 -> "Null short LC"
        value ushr 24 == 1 ->
            "Activity update · TS1 ${activity((value ushr 20) and 15)} · TS2 ${activity((value ushr 16) and 15)}"
        else -> "Short LC · opcode 0x${hex(value ushr 24,1)}"
    }

internal fun dmrSignalDetails(s: DmrSignalling): String =
    buildString {
            fun position(p: VoiceDataPosition) = "${p.sample}+${p.third}/3"
            s.idle?.let {
                appendLine(
                    "Repeater CC${it.color} · idle bursts in last run: TS1 ${it.slot1Bursts}, TS2 ${it.slot2Bursts}"
                )
                appendLine(
                    "Idle observations at IQ ${position(it.first)} through ${position(it.last)}"
                )
            }
            s.shortLc?.let {
                appendLine(
                    "${it.description()} · 0x${hex(it.value,7)} · ${it.count} verified · IQ ${position(it.last)}"
                )
            }
            s.control?.let {
                appendLine("${it.description()} · ${it.fields()}")
                appendLine("${it.hex.uppercase()} · ${it.count} verified · IQ ${position(it.last)}")
            }
        }
        .trimEnd()
