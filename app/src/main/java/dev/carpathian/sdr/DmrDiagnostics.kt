package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.voice.*
import java.util.Locale

/** Same snapshot for selectable text and clipboard; never polls JNI/UI-owned devices. */
internal fun dmrIqDiagnosticsText(v: VoiceSnapshot, audio: RadioState?): String = buildString {
    appendLine("DMR · ${v.status} · ${if(v.enabled) "On" else "Off"}")
    appendLine(
        "Voice API ${VoiceHost.API_VERSION} · revision ${v.revision} · audio epoch ${v.audioEpoch}"
    )
    v.source?.let { s ->
        appendLine("Source ${s.clock.sourceId} · segment ${s.clock.segmentId}")
        appendLine(
            "IQ ${s.clock.sampleRate} complex/s · RF center ${s.clock.hardwareCenterHz} Hz · channel ${s.channelHz} Hz"
        )
    } ?: appendLine("Source unknown / waiting for IQ")
    appendLine("Next original complex sample: ${v.nextComplexSample ?: "unknown"}")
    v.signalling?.let { appendLine(dmrSignalDetails(it)) }
    v.retiredSegment?.let { last ->
        appendLine("Last retired decoder segment: revision ${last.revision} · ${last.reason}")
        appendLine(
            "Retired source ${last.source.clock.sourceId} · segment ${last.source.clock.segmentId}"
        )
        appendLine(
            "Retired IQ ${last.source.clock.sampleRate} complex/s · RF center ${last.source.clock.hardwareCenterHz} Hz · channel ${last.source.channelHz} Hz"
        )
        appendLine(
            "Last published through original complex sample: ${last.observedThroughComplexSample} (exclusive)"
        )
        val d = last.diagnostics
        appendLine(
            "Retired codec received=${d.received} emitted=${d.emitted} withheld=${d.suppressed} concealed=${d.concealed} LC CRC=${d.crcFailures} signaling=${d.signalingFailures}"
        )
    }
    appendLine(
        "Input queue ${v.queued}/${VoiceHost.CAPACITY} · high water ${v.highWater} · max block ${VoiceHost.MAX_COMPLEX} complex"
    )
    appendLine(
        "IQ offered=${v.offered} accepted=${v.accepted} overflow=${v.overflow} clock gaps=${v.gaps} stale=${v.stale}"
    )
    appendLine(
        "Speech queue drops=${v.audioDrops} · capacity ${VoiceHost.AUDIO_CAPACITY} · age limit 500 ms"
    )
    appendLine(
        "Input forms: " +
            v.slots.joinToString { "${it.inputKind.name.lowercase()}:${dmrCallSlotLabel(it)}" }
    )
    appendLine(
        "Discarded accepted IQ: blocks=${v.discardedIqBlocks} complex samples=${v.discardedIqComplex}"
    )
    val total = v.observedDiagnostics
    appendLine(
        "Codec observed lifetime received=${total.received} emitted=${total.emitted} withheld=${total.suppressed} concealed=${total.concealed}"
    )
    appendLine(
        "Observed lifetime LC CRC=${total.crcFailures} signaling=${total.signalingFailures} call starts=${total.callStarts} native output drops=${total.outputDrops}"
    )
    if (v.source == null)
        appendLine(
            "Current native backend counters cleared; observed lifetime/retired segment above retain published evidence."
        )
    val d = v.diagnostics
    appendLine(
        "Codec current backend received=${d.received} emitted=${d.emitted} withheld=${d.suppressed} concealed=${d.concealed}"
    )
    appendLine(
        "LC CRC=${d.crcFailures} signaling=${d.signalingFailures} call starts=${d.callStarts} native output drops=${d.outputDrops}"
    )
    if (v.inputNanos > 0)
        appendLine(
            "Worker CPU/input %.3f · wall/input %.3f"
                .format(
                    Locale.US,
                    v.cpuNanos.toDouble() / v.inputNanos,
                    v.wallNanos.toDouble() / v.inputNanos,
                )
        )
    appendLine(
        "Worker CPU=${v.cpuNanos} ns · wall=${v.wallNanos} ns · IQ duration=${v.inputNanos} ns"
    )
    appendLine(
        "Slot=${v.options.slot.takeIf { it!=0 } ?: "Auto"} color=${v.options.color.takeIf { it>=0 } ?: "All"} destination=${v.options.target.takeIf { it!=0L } ?: "All"}"
    )
    appendLine("Ignore privacy mute (test only)=${v.options.ignorePrivacyMute}")
    appendLine(
        "Complete DMR packets require header/packet CRC; embedded checksums are descriptive."
    )
    appendLine(
        "Native unsupported includes unrecognized applications and NMEA defects; CRC-valid packets remain visible."
    )
    appendLine("Key selection: ${v.keyStatus.state}")
    v.keyStatus.spec?.let {
        if (it.algorithm == dev.carpathian.sdr.core.decoders.voice.VoiceKeySpec.MOTOROLA_BP)
            appendLine("Motorola Basic Privacy selected · channel=${it.channelHz} Hz")
        else appendLine("Key algorithm=${it.algorithm} ID=${it.keyId} channel=${it.channelHz} Hz")
    }
    v.crypto.forEach {
        appendLine(
            "Crypto logical slot ${it.slot}: ${it.state} · algorithm=${it.algorithm ?: "unknown"} FID=${it.manufacturer ?: "unknown"} key ID=${it.keyId ?: "unknown"}"
        )
    }
    appendLine(
        "Call-event journal evictions=${v.callEventDrops} (metadata only; not IQ or speech drops)"
    )
    appendLine(
        "Call events use original IQ observation positions, not exact PTT times. READY does not authenticate a key."
    )
    appendLine(
        "PI headers=${total.privacyHeaders} rejected/unsupported headers=${total.privacyFailures} keyed frames=${total.decrypted} withheld frames=${total.cryptoWithheld}"
    )
    val data = v.data
    appendLine(
        "Data host lifetime: queued=${data.queued}/64 highWater=${data.highWater} overflow=${data.lostEvents} discarded=${data.discardedEvents} rejected=${data.rejectedEvents}"
    )
    for ((label, stats) in
        listOf(
            "current backend" to data.diagnostics,
            "observed lifetime" to data.observedDiagnostics,
        )) {
        appendLine(
            "Data $label: headers=${stats.headers} packets=${stats.packets} messages=${stats.messages} duplicates=${stats.duplicates} unsupported=${stats.unsupported}"
        )
        appendLine(
            "Data $label: FEC=${stats.fecFailures} headerCRC=${stats.headerCrcFailures} packetCRC=${stats.packetCrcFailures} malformed=${stats.malformed} sequence=${stats.sequenceFailures} incomplete=${stats.incomplete} timeouts=${stats.timeouts}"
        )
        appendLine(
            "Data $label: nativeOverflow=${stats.nativeOutputDrops} IQoutputOverflow=${stats.iqOutputDrops} nativeDiscarded=${stats.nativeDiscarded} bridgeDiscarded=${stats.bridgeDiscarded}"
        )
    }
    appendLine(
        "Incomplete packets are not CRC-validated messages or proof of USB loss. Message content is excluded from diagnostics."
    )
    if (audio != null) {
        appendLine("Speaker: ${audio.audioStatus}")
        appendLine(
            "Speaker queue %.0f ms · starvation %d · PCM drops %d · xruns %d · clock %d ppm"
                .format(
                    Locale.US,
                    audio.audioQueuedMs,
                    audio.audioUnderruns,
                    audio.audioOverruns,
                    audio.audioXruns,
                    audio.audioClockPpm,
                )
        )
        appendLine(
            "Audio IQ missing complex samples=${audio.audioIqDropped} · suspended=${audio.audioSuspended} reconnecting=${audio.audioRecovering} muted=${audio.muted}"
        )
    } else appendLine("Speaker diagnostics unavailable")
    v.failure?.let { appendLine("Worker failure: $it") }
    appendLine(
        "Counter scopes: IQ/discarded/observed totals are host lifetime; native current backend resets on retirement; last segment is historical. Observed totals include only published counters, not in-flight stale results or unobserved EOF updates. Speaker counters are audio-session scoped. Compare deltas during a continuous call."
    )
    append(
        "Withheld includes signaling/privacy/unsupported input gates. Starvation can also occur during idle periods."
    )
}

internal fun dmrCallSlotLabel(call: VoiceCall): String =
    when {
        !call.slotKnown -> "Handheld · slot unknown"
        call.inputKind == VoiceInputKind.DIRECT -> "Direct · Slot ${call.slot}"
        else -> "Slot ${call.slot}"
    }
