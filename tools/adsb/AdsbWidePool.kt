// SPDX-License-Identifier: GPL-3.0-or-later
package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.PacketOutput
import dev.carpathian.sdr.core.decoders.adsb.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs

private const val rate = 5_120_000
private const val center = AdsbIqEngine.CENTER_HZ
private const val origin = (1L shl 48) + 19
private const val tolerance = 5L // original complex samples (<1 us)
private val splits =
    listOf(intArrayOf(16_384), intArrayOf(1, 2, 7, 31, 503, 4093), IntArray(16) { 252 * (it + 1) })

private data class Stamp(val hex: String, val first: Long, val last: Long)

private fun AdsbEvent.Frame.stamp() = Stamp(decoded.frame.hex, preambleSample, observedSample)

private fun stat(s: String, key: String) =
    Regex("(?:^| )$key=(-?[0-9]+)(?: |$)").find(s)!!.groupValues[1].toLong()

private fun runScene(
    bytes: ByteArray,
    widths: IntArray,
    signed: Boolean = true,
    cut: Int = 0,
    lost: Int = 0,
    clockAt: (Long) -> Long? = { null },
): List<Stamp> =
    Session(rate, utc = null, sampleZeroUtcAt = clockAt).use { s ->
        val route = s.route()
        try {
            route.start()
            check(route.awaitReady())
            val stride = if (signed) 4 else 2
            if (cut > 0) {
                s.feed(bytes.copyOfRange(0, cut * stride), widths, origin, cs16 = signed)
                check(s.firstPublished.await(2, TimeUnit.SECONDS))
                // Even when the device cannot count a loss, the explicit flag breaks continuity.
                val marker = bytes.copyOfRange(cut * stride, (cut + 1) * stride)
                check(
                    Wp1Native.push(
                        s.handle,
                        marker,
                        1,
                        signed,
                        origin + cut + lost,
                        center,
                        0,
                        lost == 0,
                    )
                )
            }
            val next = if (cut > 0) cut + 1 else 0
            val through =
                s.feed(
                    bytes.copyOfRange(next * stride, bytes.size),
                    widths,
                    origin + next + lost,
                    cs16 = signed,
                )
            check(route.finish(PoolRoute.Fence(0, through))) { "${s.errors} ${route.summary}" }
            s.assertComplete()
            val stats = checkNotNull(route.summary)
            check(
                stat(stats, "scannerRate") == 2_048_000L &&
                    stat(stats, "workerInputComplex") == (bytes.size / stride).toLong()
            ) {
                stats
            }
            check(stat(stats, "outputDrop") == 0L && stat(stats, "poolSkip") == 0L)
            if (cut == 0) check(stat(stats, "magnitudes") == (4L * (bytes.size / stride) + 8) / 10)
            else {
                check(stat(stats, "missingComplex") == lost.toLong())
                check(stat(stats, "unlocated") == if (lost == 0) 1L else 0L)
            }
            s.frames().map { frame ->
                check(frame.source.sampleRate == rate && frame.source.hardwareCenterHz == center)
                check(frame.source.sampleZeroUtcMillis == clockAt(frame.observedSample))
                check(frame.observedSample < through)
                frame.stamp()
            }
        } finally {
            route.stop()
            route.awaitClosed()
        }
    }

private fun checkScenes(dir: File) {
    for (name in listOf("clean", "weak", "weak-limit", "noise", "short-end")) {
        val bytes = File(dir, "$name.cs16").readBytes()
        val expected =
            File(dir, "$name.tsv").readLines().map {
                val (hex, first, last) = it.split('\t')
                Stamp(hex, origin + first.toLong(), origin + last.toLong())
            }
        val reference = File(dir, "$name.oracle").readLines()
        val events = runScene(bytes, splits.first())
        for (widths in splits.drop(1)) check(runScene(bytes, widths) == events) { "$name split" }
        val words = events.map { it.hex }
        println(
            "SCENE $name injected=${expected.size} accepted=${words.size} oracle=${reference.size} " +
                "missing=${expected.map { it.hex } - words.toSet()} oracleMissing=${expected.map { it.hex } - reference.toSet()}"
        )
        check(words == expected.map { it.hex }.filter { it in words }) {
            "$name duplicate, out of order or extra $events"
        }
        check(words.containsAll(reference)) {
            "$name oracle-only valid frame ${reference - words.toSet()}"
        }
        if (name in listOf("clean", "noise", "short-end"))
            check(events.size == expected.size) { "$name $events" }
        for (event in events) {
            val truth = expected.single { it.hex == event.hex }
            println(
                "FRAME $name ${event.hex} first=${event.first} last=${event.last} " +
                    "preambleError=${event.first - truth.first} observedError=${event.last - truth.last}"
            )
            check(
                abs(event.first - truth.first) <= tolerance &&
                    abs(event.last - truth.last) <= tolerance
            )
        }
        if (name == "clean") {
            // A newly dated contiguous capture may fall inside this single pool block.
            check(
                runScene(
                    bytes,
                    splits.first(),
                    clockAt = { sample -> if (sample < origin + 5000) null else 1_200_000L },
                ) == events
            )
            println(
                "PASS later dated capture supplies UTC at the frame sample and preserves scanner continuity"
            )
            for (width in 252..4032 step 252) {
                check(runScene(bytes, intArrayOf(width)) == events) { "USB width=$width" }
            }
            println(
                "PASS all 16 fixed USB widths, 252 through 4032, identical ordered bytes and both stamps"
            )
            val first = expected.first()
            val end = (first.last - origin + 1).toInt()
            val complete = runScene(bytes.copyOf(end * 4), splits[1])
            println("Exact-end long: $complete expected=$first")
            check(
                complete.size == 1 &&
                    complete[0].hex == first.hex &&
                    abs(complete[0].first - first.first) <= tolerance &&
                    abs(complete[0].last - first.last) <= tolerance
            )
            val truncated =
                (1..6).map { cutSamples ->
                    runScene(bytes.copyOf((end - cutSamples) * 4), splits[1]).size
                }
            println("EOF long accepted after removing 1..6 original samples: $truncated")
            check(truncated.all { it == 0 })
            for ((index, frame) in expected.withIndex()) {
                val fence = (frame.last - origin + 1).toInt()
                val completePrefix = runScene(bytes.copyOf(4 * fence), splits[0])
                val cutPrefix = runScene(bytes.copyOf(4 * (fence - 1)), splits[0])
                println(
                    "EOF phase index=$index complete=${completePrefix.size} cutOne=${cutPrefix.size}"
                )
                check(completePrefix.map { it.hex } == words.take(index + 1))
                check(cutPrefix.map { it.hex } == words.take(index))
            }
            for (lost in listOf(0, 123)) {
                val after = runScene(bytes, splits[1], cut = 1217, lost = lost)
                check(after.map { it.hex } == words.drop(1))
                for ((a, e) in after.zip(expected.drop(1))) {
                    check(
                        abs(a.first - e.first - lost) <= tolerance &&
                            abs(a.last - e.last - lost) <= tolerance
                    )
                }
            }
            val cu8 =
                ByteArray(bytes.size / 2) { i ->
                    val v =
                        ((bytes[2 * i].toInt() and 255) or (bytes[2 * i + 1].toInt() shl 8))
                            .toShort()
                    Math.round(v / 32768.0 * 127.5 + 127.5).toInt().coerceIn(0, 255).toByte()
                }
            val quantized = runScene(cu8, splits[2], signed = false).map { it.hex }
            println("CU8 known clean words=$quantized")
            check(quantized == words)
            println(
                "PASS CU8, signed-16, complete/truncated long EOF, known +123 and unlocated inside-frame gaps"
            )
        }
        if (name == "short-end") {
            val truncated =
                (1..6).map { cutSamples ->
                    runScene(bytes.copyOf(bytes.size - 4 * cutSamples), splits[1]).size
                }
            println("EOF short accepted after removing 1..6 original samples: $truncated")
            check(truncated.all { it == 0 })
        }
    }
}

private fun cancellation(bytes: ByteArray) {
    for (action in listOf("stop", "retune", "disable", "replace")) Session(rate).use { s ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val route =
            s.route(4) { events ->
                if (events.any { it is PacketOutput.Data }) {
                    entered.countDown()
                    check(release.await(4, TimeUnit.SECONDS))
                }
            }
        try {
            route.start()
            check(route.awaitReady())
            s.feed(bytes, startIndex = origin, cs16 = true)
            check(entered.await(2, TimeUnit.SECONDS))
            val through = s.feed(bytes, intArrayOf(252), origin + bytes.size / 4, cs16 = true)
            when (action) {
                "stop" -> route.stop()
                "disable" -> s.host.setEnabled(false)
                "replace" -> s.host.beginSource("replacement")
                else -> {
                    s.host.invalidate("retune")
                    s.generation.incrementAndGet()
                    s.currentCenter.set(
                        center + rate
                    ) // Leave the translated 1090 MHz capture span.
                }
            }
            route.signalControl()
            release.countDown()
            if (action != "stop") {
                // Observe the action's own rejection before stopping the owner for cleanup.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                while (route.summary?.contains("active=false") != true) {
                    check(System.nanoTime() < deadline) { "$action did not retire the old reader" }
                    Thread.sleep(1)
                }
                check(stat(route.summary!!, "staleReports") > 0)
            }
            route.stop()
            route.awaitClosed()
            check(s.errors.isEmpty() && s.frames().isEmpty() && s.targets.state.value.isEmpty())
            check(s.accepted.none { it == PacketOutput.End })
            val stats = route.summary!!
            check(stat(stats, "staleReports") > 0L && stat(stats, "outputDrop") > 0L)
            val p = s.poolStats()
            check(p[3] == 0L && p[6] == 0L && p[8] == 0L && stat(stats, "poolSkip") == 0L)
            println(
                "PASS held reader $action sourceThrough=$through producerDrop=${p[3]} vfoSkip=${p[6]} spectrumSkip=${p[8]} $stats"
            )
        } finally {
            release.countDown()
            route.stop()
            route.awaitClosed()
        }
    }
}

private fun replay(file: File): List<AdsbEvent.Frame> {
    val input: RecordedIqSource =
        if (file.extension == "sigmf") SigMfReplaySource(file) else ReplaySource(file)
    val cfg = input.replayConfig
    val signed = input.capabilities.sampleFormat == SampleFormat.CS16_LE
    val acquisition =
        AcquisitionSession(input, cfg, if (signed) ReceiverInput.WP1_CS16 else ReceiverInput.CU8)
    Session(
            cfg.sampleRate,
            utc = input.replayUtcMillis,
            blockComplex = input.capabilities.maxComplexSamplesPerBlock,
            sampleZeroUtcAt = input::sampleZeroUtcAt,
        )
        .use { s ->
            val route =
                s.route(
                    adsbQueueBlocks(cfg.sampleRate, input.capabilities.maxComplexSamplesPerBlock)
                )
            var through = 0L
            try {
                route.start()
                check(route.awaitReady())
                acquisition.stream(
                    object : AcquisitionSession.Listener {
                        override fun onReady(description: String) {}

                        override fun onBlock(block: BorrowedIqBlock) {
                            check(
                                Wp1Native.push(
                                    s.handle,
                                    block.bytes,
                                    block.complexCount,
                                    signed,
                                    block.firstComplexSample,
                                    block.recordedCenterHz ?: cfg.frequencyHz,
                                    0,
                                    block.discontinuity != null,
                                )
                            )
                            through = block.firstComplexSample + block.complexCount
                        }
                    }
                )
                check(route.finish(PoolRoute.Fence(0, through))) { "${s.errors} ${route.summary}" }
                s.assertComplete()
                val frames = s.frames()
                val valid =
                    frames.filter {
                        it.decoded.frame.df in 17..18 && it.decoded.frame.syndrome == 0
                    }
                // History/target tables are bounded. Derive every decoded CPR update in event
                // order.
                val tracks = ReceivedTargetRepository()
                var positionUpdates = 0
                for (event in s.accepted) {
                    tracks.event("adsb", event)
                    if (event is PacketOutput.Data) {
                        tracks.publish()
                        val report = tracks.enriched(event.report) as AdsbPacketReport
                        val position = report.resolvedPosition
                        if (position != null && position.sample == report.observedSample) {
                            ++positionUpdates
                            println(
                                "RF_POSITION ${file.name} ${report.event.decoded.icao} " +
                                    "${position.sample} ${position.value.latitude} ${position.value.longitude}"
                            )
                        }
                    }
                }
                println(
                    "REPLAY ${file.name} source=${cfg.sampleRate} frames=${frames.size} " +
                        "DF17=${valid.count { it.decoded.frame.df == 17 }} DF18=${valid.count { it.decoded.frame.df == 18 }} " +
                        "unique=${valid.distinctBy { it.decoded.frame.hex }.size} repeatedPayloads=${valid.size-valid.distinctBy { it.decoded.frame.hex }.size} " +
                        "duplicateStamps=${frames.size-frames.distinctBy { it.stamp() }.size} positions=$positionUpdates " +
                        "through=$through ${route.summary}"
                )
                frames.forEach {
                    println(
                        "RF_FRAME ${file.name} ${it.decoded.frame.hex} ${it.preambleSample} ${it.observedSample} ${it.source.utcMillis(it.observedSample)}"
                    )
                }
                check(
                    stat(route.summary!!, "poolSkip") == 0L &&
                        stat(route.summary!!, "outputDrop") == 0L
                )
                return frames
            } finally {
                acquisition.close()
                route.stop()
                route.awaitClosed()
            }
        }
}

private fun captureAndReplay(dir: File) {
    val bytes = File(dir, "clean.cs16").readBytes()
    val file =
        File(
            java.nio.file.Files.createTempDirectory(dir.toPath(), "capture").toFile(),
            "generated.sigmf",
        )
    val finished = CountDownLatch(1)
    var saved = false
    val capture =
        SigMfCapture(
            file,
            SampleFormat.CS16_LE,
            rate,
            bytes.size / 4L,
            4032,
            "Generated source",
            "Host test",
            ReceiverSettings.DEFAULT,
            center,
            0,
        ) { ok, result ->
            println(result)
            saved = ok
            finished.countDown()
        }
    Session(rate, utc = null).use { s ->
        var at = 0
        fun push(n: Int) {
            val b = bytes.copyOfRange(at * 4, (at + n) * 4)
            val block = BorrowedIqBlock(b, b.size, SampleFormat.CS16_LE, origin + at)
            capture.offer(block, center)
            check(Wp1Native.push(s.handle, b, n, true, block.firstComplexSample, center, 0, false))
            at += n
        }
        push(252)
        val route = s.route()
        try {
            route.start()
            check(route.awaitReady())
            while (at < bytes.size / 4) push(minOf(4032, bytes.size / 4 - at))
            check(route.finish(PoolRoute.Fence(0, origin + at)))
            s.assertComplete()
            check(finished.await(3, TimeUnit.SECONDS) && saved)
            val archive = SigMfArchive.inspect(file)
            require(
                archive.recording.sampleRate == rate &&
                    archive.recording.format == SampleFormat.CS16_LE
            )
            check(archive.recording.segments.single().globalIndex == origin)
            var verified = 0
            SigMfArchive.readBlocks(file, archive) { hz, b ->
                check(hz == center && b.firstComplexSample == origin + verified / 4)
                for (i in 0 until b.byteCount) check(bytes[verified + i] == b.bytes[i])
                verified += b.byteCount
                true
            }
            check(verified == bytes.size)
            val live = s.frames()
            val fromFile = replay(file)
            check(
                live.size == 5 &&
                    live.map { it.decoded.frame.hex } == fromFile.map { it.decoded.frame.hex }
            )
            for ((a, b) in live.zip(fromFile)) {
                // Different attach origins can change the FIR grid by half a scanner tick.
                check(abs(a.preambleSample - b.preambleSample) <= tolerance)
                check(
                    a.source.sampleZeroUtcMillis == null &&
                        b.source.utcMillis(b.observedSample) != null
                )
            }
            println(
                "PASS enabled in an open source/capture session: bytes=$verified format=ci16_le rate=$rate center=$center"
            )
        } finally {
            route.stop()
            route.awaitClosed()
        }
    }
}

// Pace the real WP1 producer on absolute deadlines; spectrum and VFO are independent readers.
// One strong/weak fixture block every ~second, deterministic complex noise in between.
private fun paced(dir: File) {
    val width = 4032
    val capacity = adsbQueueBlocks(rate, width)
    val signal = File(dir, "clean.cs16").readBytes().copyOf(width * 4)
    val noise = ByteArray(width * 4)
    val rng = java.util.Random(1090)
    for (i in noise.indices step 2) {
        val value = (rng.nextGaussian() * 32).toInt()
        noise[i] = value.toByte()
        noise[i + 1] = (value shr 8).toByte()
    }
    Session(rate, blockComplex = width).use { s ->
        val route = s.route(capacity)
        try {
            route.start()
            check(route.awaitReady())
            val bins = FloatArray(2048)
            val raw = FloatArray(1024)
            val audio = FloatArray(1024)
            val stamp = LongArray(5)
            var sequence = 0L
            var displays = 0L
            val start = System.nanoTime()
            var through = 0L
            var startup: LongArray? = null
            var block = 0
            while (through < 15L * rate) {
                val data = if (block % 1270 == 0) signal else noise
                check(Wp1Native.push(s.handle, data, width, true, through, center, 0, false))
                through += width
                while (Wp1Native.readPcm(s.handle, 0, 0, raw, audio, stamp) > 0) {}
                if (
                    block++ % 40 == 0 &&
                        Wp1Native.readSpectrum(s.handle, 0, sequence, bins, stamp) > 0
                ) {
                    sequence = stamp[0]
                    check(stamp[2] == center && stamp[1] <= through)
                    displays++
                }
                val deadline = start + through * 1_000_000_000L / rate
                while (true) {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0L) break
                    LockSupport.parkNanos(remaining)
                }
                if (startup == null && through >= 10L * rate) {
                    startup = s.poolStats()
                    println(
                        "PACED startup through=$through producerDrops=${startup[3]} vfoSkips=${startup[6]} " +
                            "spectrumSkips=${startup[8]} readerSnapshot=${route.summary}"
                    )
                }
            }
            check(route.finish(PoolRoute.Fence(0, through)))
            s.assertComplete()
            val end = s.poolStats()
            val totals = checkNotNull(route.summary)
            val initial = checkNotNull(startup)
            val seconds = through.toDouble() / rate
            println(
                "PACED total sourceSeconds=$seconds wallSeconds=${(System.nanoTime()-start)*1e-9} " +
                    "spectrumFramesRead=$displays producerDrops=${end[3]} vfoSkips=${end[6]} spectrumSkips=${end[8]} " +
                    "workerCpuMsPerSecond=${stat(totals,"workerCpuNs") / seconds / 1e6} " +
                    "scannerReaderCpuMsPerSecond=${stat(totals,"readerCpuNs") / seconds / 1e6} $totals"
            )
            println(
                "PACED steady producerDrops=${end[3]-initial[3]} vfoSkips=${end[6]-initial[6]} spectrumSkips=${end[8]-initial[8]}"
            )
            for (key in
                listOf(
                    "poolSkip",
                    "gaps",
                    "outputDrop",
                    "staleBatches",
                    "rejectedInput",
                    "workerFailures",
                )) check(stat(totals, key) == 0L)
            check(displays > 0 && through == stat(totals, "workerInputComplex"))
        } finally {
            route.stop()
            route.awaitClosed()
        }
    }
}

fun main(args: Array<String>) {
    when (args.first()) {
        "replay" -> args.drop(1).forEach { replay(File(it)) }
        "scenes" -> {
            val dir = File(args[1])
            checkScenes(dir)
            cancellation(File(dir, "clean.cs16").readBytes())
            captureAndReplay(dir)
            paced(dir)
        }
        else -> error("unknown wide test")
    }
}
