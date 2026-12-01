package dev.carpathian.sdr

import com.google.gson.GsonBuilder
import dev.carpathian.sdr.core.ProcessingRates
import dev.carpathian.sdr.core.signalid.ProbePlan
import dev.carpathian.sdr.core.signalid.SignalTimeRange
import dev.carpathian.sdr.core.signalid.SpectrogramView
import dev.carpathian.sdr.core.signalid.defaultSpectrogramView
import java.io.File
import java.io.RandomAccessFile
import java.lang.management.ManagementFactory

private data class Window(
    val name: String,
    val file: String,
    val dataOffset: Long,
    val width: Int,
    val rate: Int,
    val center: Long,
    val target: Long,
    val bandwidth: Int,
    val start: Long,
    val samples: Long,
    val selectedWidth: Int? = null,
    val gapAt: Long? = null,
    val peerOffset: Int? = null,
    // Optional frozen detail check. Omitting it preserves the usual replay JSON output.
    val spectrogramRangeMs: DoubleArray? = null,
)

private data class Observation(
    val window: String,
    val cpuMs: Long,
    val wallMs: Long,
    val card: SignalCard?,
    val error: String?,
    val peerFrames: Int = 0,
    val peerStats: LongArray? = null,
    val retainedTapBytes: Long = 0,
)

private fun replay(w: Window): Observation {
    val clock = ManagementFactory.getThreadMXBean()
    val cpu = clock.currentThreadCpuTime
    val start = System.nanoTime()
    val block = minOf(8192, ProcessingRates.blockLimit(w.rate))
    val bytes = ByteArray(block * w.width)
    val wp = Wp1Native.open(w.rate, block, w.center, 2, 0, 10000, false, -120f)
    val peer = w.peerOffset?.let { M17PoolNative.attach(wp, w.rate, w.center, it, 128) }
    val peerStats = peer?.let { LongArray(3) }
    val timing = LongArray(6)
    val frame = ByteArray(30)
    var frames = 0
    var card: SignalCard? = null
    var error: String? = null
    lateinit var reader: SignalIdReader
    lateinit var route: PoolRoute<Long>
    route =
        PoolRoute(
            "signal-id-test",
            { 1L },
            { _ ->
                SignalIdReader(
                        wp,
                        ProbePlan(
                            w.rate,
                            w.center,
                            w.target,
                            w.bandwidth,
                            w.selectedWidth
                                ?: dev.carpathian.sdr.core.signalid.TargetWidths.fallback(
                                    w.target,
                                    w.bandwidth,
                                ),
                        ),
                        block,
                        1,
                    ) { c ->
                        card = c
                        route.stop()
                    }
                    .also { reader = it }
            },
            { g, hz -> g == 0 && hz == w.center },
            { error = it },
        )
    try {
        route.startOnOwner()
        route.poll()
        RandomAccessFile(w.file, "r").use { input ->
            var first = w.start
            input.seek(w.dataOffset + first * w.width)
            while (
                first < w.start + w.samples && !route.isClosed && card == null && error == null
            ) {
                val count = minOf(block.toLong(), w.start + w.samples - first).toInt()
                input.readFully(bytes, 0, count * w.width)
                check(
                    Wp1Native.pushSlice(
                        wp,
                        bytes,
                        0,
                        count,
                        w.width,
                        first,
                        w.center,
                        0,
                        w.gapAt?.let { it in first until first + count } == true,
                    )
                )
                val end = first + count
                while (
                    card == null &&
                        error == null &&
                        !route.isClosed &&
                        (reader.observedThrough ?: -1) < end
                ) {
                    val seq = route.outputSequence()
                    if (!route.poll() && !route.isClosed) route.awaitOutput(seq, 50)
                    check(System.nanoTime() - start < 90_000_000_000L) { "stalled at $first" }
                }
                if (peer != null) {
                    while (!M17PoolNative.reached(peer, 0, end)) Thread.yield()
                    while (M17PoolNative.read(peer, frame, timing) != 0) frames++
                }
                first = end
            }
            if (!route.isClosed && card == null) {
                route.requestEnd(PoolRoute.Fence(0, first))
                while (!route.isClosed) route.poll()
            }
        }
    } finally {
        route.closeOnOwner()
        if (peer != null) {
            M17PoolNative.stats(peer, checkNotNull(peerStats))
            M17PoolNative.retire(peer)
            check(M17PoolNative.detach(peer))
            M17PoolNative.release(peer)
        }
        Wp1Native.close(wp)
    }
    return Observation(
        w.name,
        (clock.currentThreadCpuTime - cpu) / 1000000,
        (System.nanoTime() - start) / 1000000,
        card,
        error,
        frames,
        peerStats,
        8L * block * ProcessingRates.queueBlocks(w.rate, block),
    )
}

fun main(args: Array<String>) {
    val gson = GsonBuilder().serializeSpecialFloatingPointValues().serializeNulls().create()
    val windows = gson.fromJson(File(args[0]).readText(), Array<Window>::class.java)
    File(args[1]).bufferedWriter().use { out ->
        for (w in windows) {
            val r =
                try {
                    replay(w)
                } catch (e: Throwable) {
                    e.printStackTrace()
                    Observation(w.name, 0, 0, null, e.toString())
                }
            val result = gson.toJsonTree(r).asJsonObject
            w.spectrogramRangeMs?.let { times ->
                require(times.size == 2 && times.all { it.isFinite() } && times[1] > times[0])
                val range = SignalTimeRange(times[0], times[1])
                val features = checkNotNull(r.card?.features)
                val iq = checkNotNull(features.analysisIq)
                val detail = iq.inspect(range, false)
                result.add(
                    "spectrogramCheck",
                    gson.toJsonTree(
                        mapOf(
                            "range" to range,
                            "amplitudeVariation" to detail.amplitudeVariation,
                            "auto" to
                                defaultSpectrogramView(
                                    detail,
                                    features.family.contains("FSK", ignoreCase = true),
                                ),
                            "views" to
                                SpectrogramView.entries.associateWith { iq.spectrogram(range, it) },
                        )
                    ),
                )
            }
            out.appendLine(gson.toJson(result))
            out.flush()
            val c = r.card
            println(
                w.name +
                    " | " +
                    (r.error
                        ?: c?.proofs?.joinToString {
                            it.name + "/" + it.strength + " x" + it.count
                        }) +
                    " | " +
                    c?.features?.family +
                    " | n=" +
                    c?.features?.count +
                    " width=" +
                    c?.features?.widthMs +
                    " spacing=" +
                    c?.features?.spacingMs +
                    " low=" +
                    c?.features?.lowHz +
                    " high=" +
                    c?.features?.highHz +
                    " baud=" +
                    c?.features?.baud +
                    " drops=" +
                    c?.drops +
                    " cpu/wall=" +
                    r.cpuMs +
                    "/" +
                    r.wallMs
            )
        }
    }
}
