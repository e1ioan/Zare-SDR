package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.PacketHost
import java.util.Locale

internal fun acarsPoolDiagnosticsText(
    state: PacketHost.Snapshot,
    pool: AcarsPoolRoute.Diagnostics?,
): String = buildString {
    val currentSource = pool?.takeIf { it.sourceId == state.source }
    val active =
        currentSource?.active == true && currentSource.ticket == state.revision && state.enabled
    val status = if (active) "Active" else state.status
    appendLine("ACARS · pooled IQ · source=${state.source ?: "none"} revision=${state.revision} · $status")
    if (currentSource == null) {
        append(if (state.enabled) "Waiting for a pool attachment." else "ACARS is off.")
    } else {
        val attachment = if (active) "Attachment" else "Last attachment"
        appendLine("$attachment ${currentSource.planId} · revision=${currentSource.ticket}")
        append(currentSource.summary)
    }
}

internal fun iqDiagnosticsText(name: String, s: PacketHost.Snapshot): String = buildString {
    val d = s.iq ?: return@buildString
    fun ms(n: Long) = "%.3f".format(Locale.US, n / 1e6)
    fun ratio(a: Long, b: Long) = if (b > 0) "%.3f×".format(Locale.US, a.toDouble() / b) else "n/a"
    appendLine("$name · source=${s.source ?: "none"} revision=${s.revision} · ${s.status}")
    appendLine(
        "IQ blocks offered=${d.offeredBlocks} accepted=${d.acceptedBlocks}; observed complex samples=${d.offeredSamples}"
    )
    appendLine(
        "Block min/max=${d.minBlock}/${d.maxBlock} complex (${d.minBlock*2}/${d.maxBlock*2} bytes); decoder limit=${d.limit} complex"
    )
    appendLine(
        "Rejected input=${d.rejectedInput}; incompatible rate/center=${d.incompatible}; stale ticket/source=${d.staleOffers}"
    )
    appendLine(
        "Queue overflow events=${d.queueOverflows}; closed/finishing refusals=${d.workerRefusals}; worker errors=${d.workerFailures}"
    )
    appendLine(
        "Clock gaps=${d.sourceGaps}; positive missing complex samples=${d.missingSamples}; last expected=${d.gapExpected ?: "n/a"} actual=${d.gapActual ?: "n/a"}"
    )
    appendLine(
        "Accepted complex index range=${d.firstSample ?: "n/a"}..${d.nextSample ?: "n/a"} (end exclusive)"
    )
    appendLine(
        "Arrival spacing min/max=${d.minArrivalNanos?.let(::ms) ?: "n/a"}/${ms(d.maxArrivalNanos)} ms"
    )
    appendLine(
        "Producer host-lock wait avg/max=${ms(if(d.offeredBlocks>0)d.lockWaitNanos/d.offeredBlocks else 0)}/${ms(d.maxLockWaitNanos)} ms; offer wall avg/max=${ms(if(d.offeredBlocks>0)d.offerNanos/d.offeredBlocks else 0)}/${ms(d.maxOfferNanos)} ms"
    )
    appendLine(
        "Worker creations=${d.workerStarts}; control resets=${d.controlResets}; overflow revision resets=${d.recoveryResets}"
    )
    appendLine("Last input rejection=${d.lastReject}; last reset=${d.lastReset}")
    val w = d.worker
    if (w == null) {
        appendLine("Processing/CRC telemetry unavailable for this plugin.")
        return@buildString
    }
    appendLine(
        "Thread=${w.threadName}; Java priority=${w.javaPriority ?: "n/a"}; Android nice=${w.nativePriority ?: "n/a"}; scheduling error=${w.schedulingError ?: "none"}"
    )
    appendLine(
        "Queue snapshot=${w.queueDepth}/${w.capacity}; sampled high-water=${w.highWater}; queue wait avg/max=${ms(if(w.blocks>0)w.waitNanos/w.blocks else 0)}/${ms(w.maxWaitNanos)} ms"
    )
    appendLine(
        "Processing blocks=${w.blocks}; input duration=${ms(w.inputNanos)} ms; engine wall=${ms(w.wallNanos)} ms; thread CPU=${if(w.cpuInputNanos>0)ms(w.cpuNanos)+" ms" else "n/a"}"
    )
    appendLine(
        "Wall/input=${ratio(w.wallNanos,w.inputNanos)}; CPU/input=${ratio(w.cpuNanos,w.cpuInputNanos)}; last wall/input=${ms(w.lastWallNanos)}/${ms(w.lastInputNanos)} ms; max block ratio=%.3f×"
            .format(Locale.US, w.maxBlockRatio)
    )
    appendLine(
        "Engine resets=${w.engineResets}; queued blocks discarded=${w.discardedQueued}; superseded blocks=${w.discardedResults}; reset-discarded output events=${w.discardedOutputs}; mailbox evictions=${s.evicted}"
    )
    if (name.equals("RS41", true)) {
        appendLine(
            "Validated frame events=${w.frames}; rejected RS41 candidates (FEC/framing/required identity)=${w.unsupported}"
        )
        appendLine(
            "RS41 per-block CRC results are retained in validated frames; CRC-only rejection totals are not separately counted."
        )
    } else if (name.equals("ISM", true)) {
        appendLine(
            "Validated reading events=${w.frames}; CRC/checksum rejection totals are not separately counted."
        )
        appendLine(
            "ISM integrity is protocol-dependent: CRC8, checksum, or Nexus repeated-without-checksum."
        )
    } else appendLine("Validated frame events=${w.frames}; CRC failures=${w.crcFailures}")
    if (name.equals("ADSB", true))
        appendLine(
            "Unverified parity=${w.unverifiedParity}; unsupported format candidates=${w.unsupported}; preamble phase candidates=${w.candidates}"
        )
    if (name.equals("ACARS", true))
        appendLine("Rejected ACARS candidates (framing/parity/BCS)=${w.unsupported}")
    appendLine(
        "CRC counts are candidate hypotheses, not unique radio packets. ADS-B CRC failures count DF17; nonzero DF11/AP parity is unverified, not labelled bad CRC."
    )
    append(
        "Timings run on this device. Wall includes preemption/GC; CPU measures this worker. Ratios >1 exceed its incoming sample-duration budget. Counters restart at source start/history clear; retained packet history is separate. Index continuity cannot prove absence of upstream USB/RF loss."
    )
}
