package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.adsb.*
import dev.carpathian.sdr.core.decoders.adsb.validation.supplementalCu8Cases
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.math.*

private const val SOURCE = "receiver-adsb-host"
private const val CENTER = 1_090_000_000L
private const val UTC = 123_456_789L
private const val BLOCK = 16_384
private val fixtures = File("core/src/test/resources/decoders/adsb")
private val ordinary = intArrayOf(BLOCK)
private val irregular = intArrayOf(1, 7, 127, 2035, 3, 503, 8191)
private val runtime = object : IqWorkerRuntime {
    override fun cpuNanos() = ManagementFactory.getThreadMXBean().currentThreadCpuTime.takeIf { it >= 0 }
}

private fun stat(summary: String, name: String) =
    checkNotNull(Regex("(?:^| )$name=(-?[0-9]+)(?: |$)").find(summary)) { summary }.groupValues[1].toLong()

private fun waitUntil(label: String, condition: () -> Boolean) {
    val deadline = System.nanoTime() + 4_000_000_000
    while (!condition()) {
        check(System.nanoTime() < deadline) { label }
        Thread.sleep(1)
    }
}

internal class Session(
    val rate: Int,
    val center: Long = CENTER,
    val utc: Long? = UTC,
    val blockComplex: Int = BLOCK,
    val sampleZeroUtcAt: (Long) -> Long? = { utc },
) : AutoCloseable {
    val accepted = ConcurrentLinkedQueue<PacketOutput>()
    val firstPublished = CountDownLatch(1)
    val targets = ReceivedTargetRepository()
    val errors = ConcurrentLinkedQueue<String>()
    val generation = AtomicInteger()
    val currentCenter = AtomicLong(center)
    val host =
        IqPacketHost(AdsbIqDecoder()) { _, event ->
            targets.event("adsb", event)
            targets.publish()
            accepted.add(event)
            firstPublished.countDown()
        }
    val handle = Wp1Native.open(rate, blockComplex, center, 2, 0, 10_000, false, -120f)

    init {
        host.beginSource(SOURCE)
        host.setEnabled(true)
    }

    fun poolStats(): LongArray {
        val values = LongArray(16)
        waitUntil("producer statistics") { Wp1Native.snapshot(handle, values) }
        return values
    }

    fun route(
        // Tolerate host JVM scheduling pauses. Overflow tests request four records.
        queueBlocks: Int = 48,
        beforePublish: (List<PacketOutput>) -> Unit = {},
    ) =
        AdsbPoolRoute(
            SOURCE,
            sampleZeroUtcAt,
            handle,
            queueBlocks,
            selection = {
                val ticket = host.ticket()
                val hz = currentCenter.get()
                if (
                    host.wants(SOURCE, ticket) &&
                        kotlin.math.abs(hz - AdsbIqEngine.CENTER_HZ) <= rate / 2 - 750000 &&
                        AdsbIqEngine.scannerRate(rate) != null
                )
                    AdsbPoolRoute.Selection(ticket, rate, hz)
                else null
            },
            currentInput = { gen, hz -> gen == generation.get() && hz == currentCenter.get() },
            publish = { ticket, output, current ->
                beforePublish(output)
                host.publishExternal(SOURCE, ticket, output, current)
            },
            runtime = runtime,
            onError = { errors.add(it) },
        )

    fun feed(
        bytes: ByteArray, widths: IntArray = ordinary, startIndex: Long = 0,
        gapAt: Int? = null, cs16: Boolean = false, beforeGap: () -> Unit = {},
    ): Long {
        var at = 0
        var block = 0
        val stride = if (cs16) 4 else 2
        check(bytes.size % stride == 0)
        val total = bytes.size / stride
        while (at < total) {
            val limit = if (gapAt != null && at < gapAt) gapAt else total
            val count = minOf(widths[block++ % widths.size], limit - at)
            val first = startIndex + at + if (gapAt != null && at >= gapAt) 123 else 0
            check(Wp1Native.push(handle, bytes.copyOfRange(at * stride, (at + count) * stride),
                count, cs16, first, currentCenter.get(), generation.get(), false)) {
                "Producer drop at $first"
            }
            at += count
            if (gapAt != null && at == gapAt) beforeGap()
            if (at < total) LockSupport.parkNanos(maxOf(900_000L, count * 1_000_000_000L / rate))
        }
        return startIndex + total + if (gapAt == null) 0 else 123
    }

    fun frames() = accepted.filterIsInstance<PacketOutput.Data>().map { (it.report as AdsbPacketReport).event }

    fun assertComplete() {
        check(errors.isEmpty()) { errors.toString() }
        check(accepted.last() == PacketOutput.End && accepted.count { it == PacketOutput.End } == 1)
        check(
            host.snapshot().reports.map { (it as AdsbPacketReport).event } ==
                frames().takeLast(PACKET_HISTORY_LIMIT)
        )
        check(host.snapshot().status == "Complete")
        check(poolStats().let { it[3] == 0L && it[4] == 0L && it[6] == 0L && it[8] == 0L })
    }

    override fun close() = Wp1Native.close(handle)
}

private data class Capture(
    val frames: List<AdsbEvent.Frame>,
    val summary: String,
    val targets: List<ReceivedTarget>,
)

private fun decode(
    bytes: ByteArray, rate: Int, widths: IntArray = ordinary, gapAt: Int? = null,
    utc: Long = UTC, origin: Long = 0, cs16: Boolean = false, eofOnly: Boolean = false,
): Capture = Session(rate, utc = utc).use { session ->
    val route = session.route()
    try {
        route.start()
        check(route.awaitReady())
        val through = session.feed(bytes, widths, origin, gapAt, cs16) {
            check(session.firstPublished.await(2, TimeUnit.SECONDS)) { "Initial segment was not published" }
        }
        if (eofOnly) {
            waitUntil("short input consumed before EOF") {
                route.summary?.let { stat(it, "magnitudes") == through } == true
            }
            check(session.frames().isEmpty())
        }
        check(route.finish(PoolRoute.Fence(0, through))) { "${session.errors} ${route.summary}" }
        session.assertComplete()
        val summary = checkNotNull(route.summary)
        for (counter in listOf("outputDrop", "poolSkip", "rejectedInput", "staleReports", "workerFailures"))
            check(stat(summary, counter) == 0L) { summary }
        if (gapAt == null) check(stat(summary, "staleBatches") == 0L) { summary }
        check(stat(summary, "missingComplex") == if (gapAt == null) 0L else 123L) { summary }
        check(session.accepted.count { it is PacketOutput.Gap } == if (gapAt == null) 1 else 2)
        val frames = session.frames()
        for (frame in frames) {
            val clock = frame.source
            check(clock.sourceId == SOURCE && clock.segmentId.startsWith("$SOURCE-pool-0-"))
            check(clock.sampleRate == rate && clock.hardwareCenterHz == CENTER)
            check(clock.sampleZeroUtcMillis == utc)
            check(clock.utcMillis(frame.observedSample) == utc + frame.observedSample * 1000 / rate)
        }
        Capture(frames, summary, session.targets.state.value)
    } finally {
        route.stop()
        route.awaitClosed()
    }
}

private val counters = listOf("candidates", "validatedFrames", "crcFailures", "unverifiedParity", "unsupported")

private fun fingerprint(frame: AdsbEvent.Frame, utcOffset: Long = 0): String {
    val decoded = frame.decoded
    return "${frame.preambleSample}:${frame.observedSample}:" +
        "${checkNotNull(frame.source.utcMillis(frame.observedSample)) + utcOffset}:" +
        "${decoded.frame.hex}:${decoded.icao}:${decoded.parity}:${decoded.report}"
}

private val published = fixtures.resolve("published.hex").readLines().filter { it.isNotBlank() }

private fun fixedCases(clip: File) {
    val clean = fixtures.resolve("clean-2048000.cu8").readBytes()
    val gap = decode(clean, 2_048_000, irregular, gapAt = 2170)
    check(gap.frames.map { it.decoded.frame.hex } == published.drop(1)) { gap.frames.toString() }
    println("positive source gap: discarded split frame, preserved four following frames ${gap.summary}")

    // Same IQ payload and clock anchor as the generated capture, through production WP1 JNI.
    val bytes = clip.readBytes()
    val header = ByteBuffer.wrap(bytes)
    val magic = ByteArray(8).also { header.get(it) }
    check(String(magic, Charsets.US_ASCII) == "ASDRIQ02" && header.int == 2_048_000 && header.long == CENTER)
    check(header.int == -1 && header.long == 0L && header.long * 2 == bytes.size - 67L)
    header.position(67)
    val payload = bytes.copyOfRange(header.position(), bytes.size)
    val unifiedPhone = decode(payload, 2_048_000, utc = 0L)
    emitUnified("synthetic-phone", unifiedPhone, UTC)
    check(unifiedPhone.targets.size == 4)
    check(unifiedPhone.targets.single { it.aircraft?.icao == "4840D6" }.name == "KLM1023")
    val unifiedPosition = checkNotNull(unifiedPhone.targets.single { it.aircraft?.icao == "40621D" }.position)
    check(abs(unifiedPosition.latitude - 52.26578017412606) < 1e-8)
    check(abs(unifiedPosition.longitude - 3.938912527901786) < 1e-8)
    val phone = unifiedPhone
    check(phone.targets.mapNotNull { it.aircraft?.icao }.toSet() ==
        setOf("4840D6", "40621D", "485020", "A05F21"))
    check(phone.targets.single { it.aircraft?.icao == "40621D" }.aircraft?.altitude?.value?.value == 38000)
    println("PASS unified phone fixture: five frames, four aircraft, KLM1023, CPR and 38000 ft")

}

internal object AdsbCf32Probe {
    init { System.loadLibrary("sdr_dsp") }
    external fun magnitudes(iq: FloatArray, rate: Int, out: DoubleArray): Int
}

private data class FullResolutionScene(val iq: FloatArray, val clipped: Int)
private data class FullResolutionResult(val frames: List<AdsbEvent.Frame>, val crcFailures: Long)

private fun waveform(frames: List<ByteArray>, rate: Int, dbfs: Int): FullResolutionScene {
    val pulses = ArrayList<Double>()
    for ((index, frame) in frames.withIndex()) {
        val start = 1000.0 + index * 500
        for (offset in listOf(0.0, 1.0, 3.5, 4.5)) pulses.add(start + offset)
        for (bit in 0 until frame.size * 8) {
            val early = frame[bit / 8].toInt() and (128 ushr (bit % 8)) != 0
            pulses.add(start + 8 + bit + if (early) 0.0 else 0.5)
        }
    }
    val count = ceil((1000.0 + frames.size * 500) * rate / 1e6).toInt()
    val iq = FloatArray(2 * count)
    val amplitude = 10.0.pow(dbfs / 20.0)
    var pulse = 0
    var clipped = 0
    for (n in 0 until count) {
        val lo = n * 1e6 / rate
        val hi = (n + 1.0) * 1e6 / rate
        while (pulse < pulses.size && pulses[pulse] + 0.5 <= lo) pulse++
        var high = 0.0
        var next = pulse
        while (next < pulses.size && pulses[next] < hi) {
            high += maxOf(0.0, minOf(hi, pulses[next] + 0.5) - maxOf(lo, pulses[next]))
            next++
        }
        val level = 0.0001 + amplitude * high / (hi - lo)
        if (level > 1.0) clipped++
        // I = Q makes the diagonal complex RMS amplitude equal to this scalar level.
        iq[2*n] = level.coerceAtMost(1.0).toFloat()
        iq[2*n + 1] = iq[2*n]
    }
    return FullResolutionScene(iq, clipped)
}

private fun cs16(scene: FloatArray): Pair<ByteArray, Int> {
    val out = ByteArray(scene.size * 2)
    var rails = 0
    for (i in scene.indices step 2) {
        val re = (scene[i] * 32768).roundToInt().coerceIn(-32768, 32767)
        val im = (scene[i + 1] * 32768).roundToInt().coerceIn(-32768, 32767)
        if (re == -32768 || re == 32767 || im == -32768 || im == 32767) rails++
        out[2*i] = re.toByte()
        out[2*i + 1] = (re shr 8).toByte()
        out[2*i + 2] = im.toByte()
        out[2*i + 3] = (im shr 8).toByte()
    }
    return out to rails
}

private fun cf32(scene: FloatArray, rate: Int): FullResolutionResult {
    val out = DoubleArray(scene.size / 2)
    check(AdsbCf32Probe.magnitudes(scene, rate, out) == out.size)
    return AdsbIqEngine().use { engine ->
        val clock = IqClock(SOURCE, "cf32-host", rate, CENTER, UTC)
        val events = engine.processMagnitudes(out, out.size, 0, clock) + engine.finish()
        check(events.count { it is AdsbEvent.End } == 1)
        FullResolutionResult(events.filterIsInstance<AdsbEvent.Frame>(), engine.crcFailures)
    }
}

private fun fullResolution() {
    // These CF32 amplitudes are below a CU8 LSB and off the CS16 code grid.
    val tiny = floatArrayOf(0.000013f, -0.000045f, -0.000072f, 0.000029f)
    val tinyMagnitudes = DoubleArray(2)
    check(AdsbCf32Probe.magnitudes(tiny, 2_048_000, tinyMagnitudes) == 2)
    var dcI = 0.0
    var dcQ = 0.0
    for (n in tinyMagnitudes.indices) {
        val i = tiny[2*n].toDouble() - dcI
        val q = tiny[2*n + 1].toDouble() - dcQ
        check(abs(tinyMagnitudes[n] - hypot(i, q) / sqrt(2.0)) < 1e-18)
        dcI += i / (0.005 * 2_048_000)
        dcQ += q / (0.005 * 2_048_000)
    }
    println("PASS full-resolution CF32 samples below a CU8 LSB")
    val frames = published.map { ModeSFrame.fromHex(it).copyBytes() }
    for (rate in listOf(2_000_000, 2_048_000)) {
        for (dbfs in listOf(-40, -34, -30, -28, -26, -20, -6, 0, 2)) {
            val scene = waveform(frames, rate, dbfs)
            val (wire, rails) = cs16(scene.iq)
            val pooled = decode(wire, rate, irregular, cs16 = true)
            val floated = cf32(scene.iq, rate)
            val actual = pooled.frames
            check(actual.map { fingerprint(it) } == floated.frames.map { fingerprint(it) }) {
                "CS16/CF32 timing or decode difference at $rate / $dbfs: $actual vs ${floated.frames}"
            }
            check(actual.map { it.decoded.frame.hex } == published) { "$rate / $dbfs: $actual" }
            val expectedCrc = if (rate == 2_048_000) 5L else 0L
            check(stat(pooled.summary, "crcFailures") == expectedCrc && floated.crcFailures == expectedCrc)
            val expectedClips = when {
                dbfs < 0 -> 0
                rate == 2_000_000 -> 580
                dbfs == 0 -> 153
                else -> 321
            }
            check(scene.clipped == expectedClips && rails == expectedClips)
            for ((index, frame) in actual.withIndex()) {
                check(ModeSFrame.crc(frame.decoded.frame.copyBytes()) == 0)
                val nominalStart = (1000L + index * 500L) * rate / 1_000_000
                val apertureCount = if (rate == 2_000_000) 240L else 246L
                check(frame.preambleSample == nominalStart - 1 && frame.observedSample == nominalStart + apertureCount - 1)
            }
            println("full-resolution rate=$rate nominalDbFS=$dbfs samples=${wire.size / 4} " +
                "CF32Clip=${scene.clipped} CS16Rails=$rails valid=${actual.size} " +
                "CS16CRC=${stat(pooled.summary, "crcFailures")} CF32CRC=${floated.crcFailures} " +
                "preamble/observed=${actual.joinToString(",") { "${it.preambleSample}/${it.observedSample}" }}")
        }
        val bad = frames.first().copyOf().also { it[6] = (it[6].toInt() xor 1).toByte() }
        val noise = java.util.Random(1090)
        val negatives = listOf(
            "corrupt DF17" to waveform(listOf(bad), rate, -6).iq,
            "low Gaussian noise" to FloatArray(16_000) { (noise.nextGaussian() * 0.001).toFloat() },
            "constant carrier" to FloatArray(16_000) { 0.25f },
        )
        for ((name, iq) in negatives) {
            val pooled = decode(cs16(iq).first, rate, cs16 = true)
            val floated = cf32(iq, rate)
            val crc = stat(pooled.summary, "crcFailures")
            check(pooled.frames.isEmpty() && floated.frames.isEmpty())
            if (name == "corrupt DF17") check(crc > 0 && floated.crcFailures > 0)
            println("full-resolution negative $name rate=$rate valid=0 CS16CRC=$crc CF32CRC=${floated.crcFailures}")
        }
    }
}

fun main(args: Array<String>) {
    if (args.firstOrNull() == "--matrix") {
        val clock = args[1].toInt()
        val width = args[3].toInt()
        val hz = args.getOrNull(4)?.toLong() ?: CENTER
        Session(clock, center = hz, blockComplex = width).use { s ->
            val route = s.route()
            try {
                route.start()
                check(route.awaitReady())
                val end = s.feed(File(args[2]).readBytes(), intArrayOf(width), cs16 = true)
                check(route.finish(PoolRoute.Fence(0, end))) { "${s.errors} ${route.summary}" }
                s.assertComplete()
                for (frame in s.frames()) println(
                    "FRAME ${frame.decoded.frame.hex} ${frame.preambleSample}"
                )
                println("STATS ${route.summary}")
            } finally {
                route.stop()
                route.awaitClosed()
            }
        }
        return
    }
    check(args.size == 1)
    fixedCases(File(args[0]))
    fullResolution()
    unifiedCu8Cases()
    unifiedSupplemental()
    recoveryCases()
    interpolationPoolCases(
        { bytes, rate, signed -> decode(bytes, rate, cs16 = signed).frames },
        { samples, rate -> cf32(samples, rate).frames },
    )
    lifecycle()
    System.getenv("ADSB_CAPTURE_DATA")?.let { recordedRecovery(File(it)) }
    System.getenv("ADSB_NOOELEC_DATA")?.let { nooelecRecovery(File(it)) }
    println("PASS WP6 ADS-B pooled JNI, CU8 goldens, full-resolution host and lifecycle")
}

private enum class Transition { Retune, Disable, Stop }

private fun lifecycle() {
    val rate = 2_048_000
    val bytes = fixtures.resolve("clean-2048000.cu8").readBytes()
    for (change in Transition.entries) Session(rate).use { session ->
        val inFlight = CountDownLatch(1)
        val release = CountDownLatch(1)
        val route = session.route { events ->
            if (inFlight.count != 0L && events.any { it is PacketOutput.Data }) {
                inFlight.countDown()
                check(release.await(4, TimeUnit.SECONDS))
            }
        }
        try {
            route.start()
            check(route.awaitReady())
            session.feed(bytes)
            check(inFlight.await(2, TimeUnit.SECONDS))
            when (change) {
                Transition.Stop -> route.stop()
                Transition.Disable -> session.host.setEnabled(false)
                Transition.Retune -> {
                    session.host.invalidate("retune away")
                    session.generation.set(1)
                    session.currentCenter.set(CENTER - 100_000)
                    session.host.invalidate("retune back")
                    session.generation.set(2)
                    session.currentCenter.set(CENTER)
                }
            }
            route.signalControl()
            release.countDown()
            if (change == Transition.Retune) {
                waitUntil("new route attached after returning to 1090 MHz") {
                    route.summary?.let { it.contains("active=true") &&
                        stat(it, "ticket") == session.host.ticket() } == true
                }
                val through = session.feed(bytes)
                check(route.finish(PoolRoute.Fence(2, through)))
                session.assertComplete()
                check(session.frames().map { it.decoded.frame.hex } == published)
                check(session.frames().all { it.source.segmentId.startsWith("$SOURCE-pool-2-") })
                check(session.targets.state.value.size == 4)
            } else {
                if (change == Transition.Stop) route.awaitClosed()
                else waitUntil("disabled route") { route.summary?.contains("active=false") == true }
                check(session.host.snapshot().reports.isEmpty() && session.targets.state.value.isEmpty())
                check(stat(checkNotNull(route.summary), "staleReports") == 5L)
                check(session.accepted.none { it == PacketOutput.End })
            }
            check(session.errors.isEmpty()) { session.errors.toString() }
            println("PASS $change rejects copied old frames at history and map gate")
        } finally {
            release.countDown()
            route.stop()
            route.awaitClosed()
        }
    }

    val prefix = ByteArray(rate / 5 * 2) { 128.toByte() }
    val cut = prefix.size / 2 + 2170
    val split = prefix + bytes.copyOfRange(0, 2500 * 2)
    Session(rate).use { session ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val route = session.route(queueBlocks = 4) {
            if (entered.count != 0L) {
                entered.countDown()
                check(release.await(4, TimeUnit.SECONDS))
            }
        }
        try {
            route.start()
            check(route.awaitReady())
            // A single outstanding callback could otherwise carry the entire preamble
            // after release. Span the preamble across more publications than this pool's
            // retention while the reader is held. The original source bytes stay identical.
            val fragment = cut - 128
            session.feed(split.copyOfRange(0, fragment * 2))
            check(entered.await(2, TimeUnit.SECONDS))
            session.feed(split.copyOfRange(fragment * 2, cut * 2), intArrayOf(1), fragment.toLong())
            release.countDown()
            waitUntil("overflow invalidated queued magnitudes") {
                route.summary?.let { stat(it, "outputDrop") > 0 && stat(it, "staleBatches") > 0 } == true
            }
            val tail = split.copyOfRange(cut * 2, split.size) + bytes
            val through = session.feed(tail, startIndex = cut.toLong())
            check(route.finish(PoolRoute.Fence(0, through)))
            session.assertComplete()
            check(session.frames().map { it.decoded.frame.hex } == published)
            check(session.frames().all { it.preambleSample > split.size / 2 })
            val summary = checkNotNull(route.summary)
            check(stat(summary, "outputDrop") > 0 && stat(summary, "poolSkip") == 0L)
            println("PASS full route ring drops split frame and recovers five new frames, producerDrops=0 peerSkips=0 $summary")
        } finally {
            release.countDown()
            route.stop()
            route.awaitClosed()
        }
    }
}

/** Pulse smearing, signed DC and quiet intervals at both true source rates. */
private fun recoveryCases() {
    val frames = published.map { ModeSFrame.fromHex(it).copyBytes() }
    for (rate in listOf(2_000_000, 2_048_000)) {
        val clean = waveform(frames, rate, -20).iq
        for (late in listOf(false, true)) {
            val impaired = FloatArray(clean.size)
            val random = java.util.Random(1090000000L)
            for (n in 0 until clean.size / 2) {
                val adjacent = (n + if (late) -1 else 1).coerceIn(0, clean.size / 2 - 1)
                val level = clean[2*n] * 0.7 + clean[2*adjacent] * 0.3
                impaired[2*n] = (0.031 + level + random.nextGaussian() * 0.0002).toFloat()
                impaired[2*n + 1] = (-0.019 + level + random.nextGaussian() * 0.0002).toFloat()
            }
            val wire = cs16(impaired).first
            for (widths in listOf(ordinary, irregular)) {
                val result = decode(wire, rate, widths, cs16 = true)
                check(result.frames.map { it.decoded.frame.hex } == published) { "$rate late=$late ${result.frames}" }
                check(result.frames.all { it.decoded.frame.syndrome == 0 })
                println("PASS pulse smearing rate=$rate late=$late split=${widths.size > 1} frames=5")
            }
            val floating = cf32(impaired, rate)
            check(floating.frames.map { it.decoded.frame.hex } == published)
        }
        val random = java.util.Random(rate.toLong())
        val noisy = FloatArray(262144) { i ->
            ((if (i % 2 == 0) 0.031 else -0.019) + random.nextGaussian() * 0.05).toFloat()
        }
        check(decode(cs16(noisy).first, rate, cs16 = true).frames.isEmpty())
        println("PASS noise with DC rate=$rate accepted=0")
        for ((name, shortRate, bytes) in supplementalCu8Cases(fixtures).filter { it.first.startsWith("short-eof") }) {
            if (shortRate != rate) continue
            val full = FloatArray(bytes.size) { i -> (bytes[i].toUByte().toInt() - 127.5f) / 127.5f }
            val result = decode(cs16(full).first, rate, irregular, cs16 = true, eofOnly = true)
            check(result.frames.size == 1 && result.frames.single().decoded.frame.df == 11) { name }
            check(result.frames.single().decoded.frame.syndrome == 0)
            // A long frame with one microsecond missing must not become a report.
            val truncated = supplementalCu8Cases(fixtures).single { it.first == "truncated-long-$rate" }.third
            val partial = FloatArray(truncated.size) { i -> (truncated[i].toUByte().toInt() - 127.5f) / 127.5f }
            check(decode(cs16(partial).first, rate, irregular, cs16 = true).frames.isEmpty())
            println("PASS normalized EOF short frame and truncated long rate=$rate")
        }
    }
}

/** Optional local RF check. The recording is supplied by the operator. */
private fun recordedRecovery(file: File) {
    val bytes = file.readBytes()
    val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    check(sha == "5fcdf30dc84bcaee288a4562c3469a431cbb7293ef402e91181a117e9753d89d") { "Unexpected RF input SHA-256 $sha" }
    val expected = fixtures.resolve("rsp-20261111-recovery.tsv").readLines()
    val quantized = ByteArray(bytes.size / 2)
    for (scalar in quantized.indices) {
        val low = bytes[2*scalar].toInt() and 255
        val high = bytes[2*scalar + 1].toInt() shl 8
        val signed = (low or high).toShort().toInt()
        quantized[scalar] = (signed / 32768.0 * 127.5 + 127.5).roundToInt().coerceIn(0,255).toByte()
    }
    val quantizedCapture = decode(quantized, 2_000_000)
    println(
        "RF quantized actual frames=${quantizedCapture.frames.size} DF17=${quantizedCapture.frames.count { it.decoded.frame.df == 17 }} positions=${quantizedCapture.targets.singleOrNull()?.aircraft?.trail?.size}"
    )
    check(quantizedCapture.frames.size == 38)
    check(quantizedCapture.frames.count { it.decoded.frame.df == 17 } == 20)
    check(quantizedCapture.targets.single().aircraft?.trail?.size == 6)
    println("PASS quantized RF CU8 DF17=20 positions=6 ${quantizedCapture.summary}")
    for (widths in listOf(ordinary, irregular)) {
        val result = decode(bytes, 2_000_000, widths, cs16 = true)
        val actual = result.frames.map { f ->
            "${f.preambleSample}\t${f.observedSample}\t${f.decoded.frame.hex}\t${f.decoded.icao}\t${f.decoded.parity}\t${f.decoded.report}"
        }
        check(actual == expected) { "RF frames differ across block splits" }
        check(result.frames.count { it.decoded.frame.df == 17 } == 27)
        check(result.frames.filter { it.decoded.frame.df == 17 }.all { it.decoded.frame.syndrome == 0 })
        val aircraft = checkNotNull(result.targets.single().aircraft)
        check(aircraft.icao == "4868B9" && aircraft.callsign?.value == "TRA6C")
        check(aircraft.trail.size == 9 && aircraft.barometricAltitudeFeet?.value == 5125)
        val position = checkNotNull(aircraft.position).value
        check(abs(position.latitude - 41.150482177734375) < 1e-8 && abs(position.longitude + 8.64208984375) < 1e-8)
        val cpu = (stat(result.summary, "readerCpuNs") + stat(result.summary, "workerCpuNs")) / 15e9
        println("PASS supplied RF split=${widths.size > 1} frames=50 DF17=27 positions=9 callsign=TRA6C CPU/input=$cpu ${result.summary}")
    }
}

private val unifiedGoldens = fixtures.resolve("unified-pool-goldens.tsv").readLines()
    .map { it.split('\t', limit = 3) }.groupBy { it[0] }

private fun emitUnified(name: String, capture: Capture, utcOffset: Long = 0) {
    val expected = unifiedGoldens.getValue(name)
    val counts = counters.joinToString(",") { stat(capture.summary, it).toString() }
    check(counts == expected.single { it[1] == "counters" }[2]) { "$name $counts" }
    val frames = capture.frames.map { fingerprint(it, utcOffset) }
    check(frames == expected.filter { it[1] == "frame" }.map { it[2] }) { "$name $frames" }
    println("UNIFIED $name counters=$counts")
    frames.forEach { println("UNIFIED_FRAME $name $it") }
}

private fun unifiedCu8Cases() {
    for (name in listOf("clean-2000000", "clean-2048000", "impaired-2048000", "stress-2048000")) {
        val rate = name.substringAfterLast('-').toInt()
        val bytes = fixtures.resolve("$name.cu8").readBytes()
        for (widths in listOf(ordinary, irregular)) {
            val capture = decode(bytes, rate, widths)
            check(capture.frames.map { it.decoded.frame.hex } == published) { "$name ${capture.frames}" }
            emitUnified(name, capture)
            val floats = FloatArray(bytes.size) { i -> (bytes[i].toUByte().toInt() - 127.5f) / 127.5f }
            val asFloat = cf32(floats, rate)
            check(asFloat.frames.map { fingerprint(it) } == capture.frames.map { fingerprint(it) })
            check(asFloat.crcFailures == stat(capture.summary, "crcFailures"))
        }
    }
    val clean = fixtures.resolve("clean-2048000.cu8").readBytes()
    val origin = (1L shl 49) + 64
    val high = decode(clean, 2_048_000, irregular, origin = origin)
    check(high.frames.map { it.decoded.frame.hex } == published)
    check(high.frames.all { it.preambleSample >= origin && it.observedSample < origin + clean.size / 2 })
    println("PASS unified high source clock frames=5")
}

private fun unifiedSupplemental() {
    for ((name, rate, bytes) in supplementalCu8Cases(fixtures)) {
        val capture = decode(bytes, rate, irregular, eofOnly = name.startsWith("short-eof"))
        if (name.contains("noise") || name.startsWith("truncated")) check(capture.frames.isEmpty())
        emitUnified(name, capture)
    }
}

private fun nooelecRecovery(file: File) {
    val bytes = file.readBytes()
    check(bytes.size == 61_440_000)
    for (widths in listOf(ordinary, irregular)) {
        val result = decode(bytes, 2_048_000, widths)
        val expected = fixtures.resolve("nooelec-20261111-recovery.tsv").readLines()
        val actual = result.frames.map { f ->
            "${f.preambleSample}\t${f.observedSample}\t${f.decoded.frame.hex}\t${f.decoded.icao}\t${f.decoded.parity}\t${f.decoded.report}"
        }
        check(actual == expected)
        check(result.frames.size == 50 && result.frames.count { it.decoded.frame.df == 17 } == 18)
        check(result.targets.single().aircraft?.trail?.size == 4)
        println("PASS Nooelec split=${widths.size > 1} frames=50 DF17=18 positions=4 ${result.summary}")
    }
}
