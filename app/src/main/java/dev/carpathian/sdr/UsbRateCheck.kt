package dev.carpathian.sdr

import dev.carpathian.sdr.core.formatIqRate
import java.util.Locale

/** Cumulative USB counters, sampled on the acquisition owner at Ready and after stream close. */
internal interface MeasuredUsbSource {
    fun lossCounters(): UsbLoss
}

internal data class UsbLoss(
    val droppedComplex: Long,
    val gapComplex: Long?,
    val unknownGaps: Long?,
    val usbErrors: Long,
)

internal data class RateCheckPoint(
    val source: UsbLoss,
    // Published blocks, dropped incoming complex samples, skipped blocks across all readers.
    val pool: LongArray?,
    val wallNs: Long,
    val cpuMs: Long,
)

internal fun rateCheckLine(
    board: String,
    rate: Int,
    ready: RateCheckPoint?,
    end: RateCheckPoint,
    streamFailed: Boolean,
): String {
    val label = "RATE CHECK $board ${formatIqRate(rate)}"
    fun delta(last: Long?, first: Long?) =
        if (last != null && first != null && last >= first) last - first else null
    val dropped = delta(end.source.droppedComplex, ready?.source?.droppedComplex)
    val gaps = delta(end.source.gapComplex, ready?.source?.gapComplex)
    val unknown = delta(end.source.unknownGaps, ready?.source?.unknownGaps)
    val errors = delta(end.source.usbErrors, ready?.source?.usbErrors)
    fun poolDelta(i: Int) = delta(end.pool?.get(i), ready?.pool?.get(i))
    val published = poolDelta(0)
    val incoming = poolDelta(1)
    val skipped = poolDelta(2)
    val duration = delta(end.wallNs, ready?.wallNs)
    val cpuTime = delta(end.cpuMs, ready?.cpuMs)
    val cpu =
        if (duration != null && duration > 0 && cpuTime != null)
            "%.1f%%".format(Locale.ROOT, cpuTime * 1e8 / duration)
        else "n/a"
    val gapsOk =
        (end.source.gapComplex == null && end.source.unknownGaps == null) ||
            (gaps == 0L && unknown == 0L)
    val pass =
        !streamFailed &&
            published != null &&
            published > 0 &&
            dropped == 0L &&
            gapsOk &&
            errors == 0L &&
            incoming == 0L &&
            skipped == 0L &&
            cpu != "n/a"
    return "$label: ${if (pass) "PASS" else "FAIL"} — droppedComplex=${dropped ?: "n/a"} " +
        "sourceGapComplex=${gaps ?: "unobservable"} unknownGaps=${unknown ?: "unobservable"} " +
        "poolDropComplex=${incoming ?: "n/a"} poolSkipBlocks=${skipped ?: "n/a"} " +
        "USBerrors=${errors ?: "n/a"} avgCPU=$cpu elapsedMs=${duration?.div(1_000_000) ?: "n/a"}" +
        when {
            ready == null -> " (before Ready)"
            streamFailed -> " (stream error)"
            published == 0L -> " (no pooled samples)"
            else -> ""
        }
}
