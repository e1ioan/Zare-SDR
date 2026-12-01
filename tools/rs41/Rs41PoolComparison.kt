package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.rs41.*
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.math.*

private const val SOURCE = "receiver-rs41-host"
private const val CENTER = 402_000_000L
private const val UTC_ZERO = 1_777_000_000_000L
private const val BLOCK = 16_384
private const val NATIVE_RATE = 2_000_000
private const val NATIVE_START = 73_001L
private val cpu = ManagementFactory.getThreadMXBean()
private val fixtures = File("core/src/test/resources/decoders/rs41")
private val ordinary = intArrayOf(BLOCK)
private val irregular = intArrayOf(1, 3, 257, BLOCK, 8191, 31, 127)
private val runtime = object : IqWorkerRuntime {
    override fun cpuNanos(): Long? = cpu.currentThreadCpuTime.takeIf { it >= 0 }
}

private data class Observation(
    val received: List<Byte>, val corrected: List<Byte>, val corrections: List<Int>,
    val headerCorrections: Int, val serial: String, val frameNumber: Int, val battery: Double?,
    val gps: Rs41GpsTime?, val position: Rs41Position?, val calibrationIndex: Int?,
    val calibration: List<Byte>?, val blocks: List<Triple<Int, Boolean, List<Byte>>>,
    val first: Long, val correctedTwice: Long, val utc: Long?,
)

private fun observe(event: Rs41Event.Frame): Observation = with(event.frame) {
    Observation(
        copyReceivedBytes().toList(), copyCorrectedBytes().toList(), correctedPositions,
        headerCorrectedBits, serial, frameNumber, batteryVolts, gpsTime, position,
        calibrationIndex, copyCalibrationBytes()?.toList(),
        blocks.map { Triple(it.type, it.crcValid, it.copyPayload().toList()) },
        event.observedSample, event.signalSampleTwice,
        event.source.utcMillis(event.signalSampleTwice / 2),
    )
}

private fun chunks(bytes: ByteArray, widths: IntArray, cut: Int? = null, bytesPerComplex: Int = 2): List<ByteArray> {
    val result = mutableListOf<ByteArray>()
    var first = 0
    while (first < bytes.size / bytesPerComplex) {
        val limit = if (cut != null && first < cut) cut else bytes.size / bytesPerComplex
        val count = minOf(widths[result.size % widths.size], limit - first)
        result += bytes.copyOfRange(bytesPerComplex * first, bytesPerComplex * (first + count))
        first += count
    }
    return result
}

private fun portable(
    blocks: List<ByteArray>, rate: Int, center: Long, cut: Int? = null, startIndex: Long = 0,
): Pair<List<Observation>, Double> {
    val source = IqClock(SOURCE, "portable", rate, center, UTC_ZERO)
    val events = mutableListOf<Rs41Event.Frame>()
    var at = 0
    val start = cpu.currentThreadCpuTime
    Rs41IqEngine().use { engine ->
        for (block in blocks) {
            val first = startIndex + at + if (cut != null && at >= cut) 123L else 0L
            events += engine.process(block, block.size / 2, first, source)
                .filterIsInstance<Rs41Event.Frame>()
            at += block.size / 2
        }
        check((engine.finish().single() as Rs41Event.End).nextSample == startIndex + at + if (cut == null) 0L else 123L)
    }
    val ratio = (cpu.currentThreadCpuTime - start) / 1e9 / (at.toDouble() / rate)
    return events.map(::observe) to ratio
}

private fun toCs16(cu8: ByteArray): ByteArray = ByteArray(cu8.size * 2).also { out ->
    cu8.forEachIndexed { i, code ->
        val scaled = (((code.toInt() and 255) - 127.5) * 32768 / 127.5)
            .roundToInt().coerceIn(-32768, 32767)
        out[2 * i] = scaled.toByte()
        out[2 * i + 1] = (scaled shr 8).toByte()
    }
}

private fun poolSnapshot(handle: Long): LongArray {
    val stats = LongArray(16)
    repeat(100) {
        if (Wp1Native.snapshot(handle, stats)) return stats
        Thread.yield()
    }
    error("Cannot read producer snapshot")
}

private fun stat(summary: String, name: String) =
    checkNotNull(Regex("(?:^| )$name=(-?[0-9]+)(?: |$)").find(summary)) { summary }
        .groupValues[1].toLong()

private class Session(rate: Int, center: Long, blockComplex: Int = BLOCK) : AutoCloseable {
    private val decoder = Rs41IqDecoder()
    val accepted = ConcurrentLinkedQueue<PacketOutput>()
    val host = IqPacketHost(decoder) { _, output -> accepted.add(output) }
    val handle = Wp1Native.open(rate, blockComplex, center, 2, 0, 10_000, false, -120f)
    val errors = ConcurrentLinkedQueue<String>()
    val generation = AtomicInteger()
    val currentCenter = AtomicLong(center)

    init {
        host.beginSource(SOURCE)
        host.setEnabled(true)
    }

    fun route(
        rate: Int, queueBlocks: Int = poolSnapshot(handle)[0].toInt(),
        beforePublish: (List<PacketOutput>) -> Unit = {},
    ) = Rs41PoolRoute(
        SOURCE, UTC_ZERO, handle, queueBlocks,
        selection = {
            val ticket = host.ticket()
            val hz = currentCenter.get()
            if (host.wants(SOURCE, ticket) && Rs41IqEngine.acceptsPool(rate, hz))
                Rs41PoolRoute.Selection(ticket, rate, hz) else null
        },
        currentInput = { gen, hz -> gen == generation.get() && hz == currentCenter.get() },
        publish = { ticket, events, current ->
            beforePublish(events)
            host.publishExternal(SOURCE, ticket, events, current)
        },
        runtime = runtime,
        onError = { errors.add(it) },
    )

    fun feed(
        blocks: List<ByteArray>, rate: Int, center: Long, gen: Int = 0, cut: Int? = null,
        cs16: Boolean = false, startIndex: Long = 0,
        nativeCs16: Boolean = false, unlocatedAt: Int? = null,
    ): Long {
        var at = 0
        for ((i, block) in blocks.withIndex()) {
            val count = block.size / if (nativeCs16) 4 else 2
            val first = startIndex + at + if (cut != null && at >= cut) 123L else 0L
            check(Wp1Native.push(handle, if (cs16) toCs16(block) else block, count, cs16 || nativeCs16,
                first, center, gen, at == unlocatedAt)) { "Producer drop at $first" }
            at += count
            if (i != blocks.lastIndex) LockSupport.parkNanos(maxOf(800_000L, count * 1_000_000_000L / rate))
        }
        return startIndex + at + if (cut == null) 0L else 123L
    }

    override fun close() = Wp1Native.close(handle)
}

private fun compare(
    name: String, blocks: List<ByteArray>, rate: Int, center: Long,
    expected: List<Observation>, portableRatio: Double, cut: Int? = null, cs16: Boolean = false,
) {
    Session(rate, center).use { s ->
        val route = s.route(rate)
        try {
            route.start()
            check(route.awaitReady())
            val through = s.feed(blocks, rate, center, cut = cut, cs16 = cs16)
            check(route.finish(PoolRoute.Fence(0, through))) { "${s.errors} ${route.summary}" }
            val events = s.accepted.toList()
            val messages = events.filterIsInstance<PacketOutput.Data>().map { (it.report as Rs41PacketReport).event }
            val actual = messages.map(::observe)
            check(actual == expected) {
                "$name actual=${actual.map { it.frameNumber to it.first }} expected=${expected.map { it.frameNumber to it.first }}"
            }
            check(s.host.snapshot().reports.map { observe((it as Rs41PacketReport).event) } == expected)
            check(s.host.snapshot().status == "Complete" && events.last() == PacketOutput.End && events.count { it == PacketOutput.End } == 1)
            check(events.count { it is PacketOutput.Gap } == if (cut == null) 1 else 2)
            check(messages.all {
                it.source.sourceId == SOURCE && it.source.segmentId.startsWith("$SOURCE-pool-0-") &&
                    it.source.sampleRate == rate && it.source.hardwareCenterHz == center &&
                    it.source.sampleZeroUtcMillis == UTC_ZERO
            })
            if (cut != null) check(messages.map { it.source.segmentId }.toSet().size == 1)
            val summary = checkNotNull(route.summary)
            for (counter in listOf("outputDrop", "poolSkip", "staleBatches", "rejectedInput", "staleReports"))
                check(stat(summary, counter) == 0L) { summary }
            check(stat(summary, "validatedFrames") == expected.size.toLong())
            check(stat(summary, "missingComplex") == if (cut == null) 0L else 123L) { summary }
            check(s.errors.isEmpty()) { s.errors.toString() }
            val inputSeconds = blocks.sumOf { it.size / 2 }.toDouble() / rate
            val native = stat(summary, "workerCpuNs")
            val pooled = if (native < 0) Double.NaN
                else (native + stat(summary, "readerCpuNs")) / 1e9 / inputSeconds
            val p = poolSnapshot(s.handle)
            check(p[3] == 0L && p[4] == 0L && p[6] == 0L && p[8] == 0L) { p.contentToString() }
            println("PASS $name rate=$rate center=$center frames=${actual.size} " +
                "timingDeltaComplex=0 portableCpu/input=$portableRatio poolCpu/input=$pooled " +
                "producerDrops=${p[3]} audioSkips=${p[6]} spectrumSkips=${p[8]} $summary")
        } finally {
            route.stop()
            route.awaitClosed()
        }
    }
}

private fun waitUntil(label: String, predicate: () -> Boolean) {
    val deadline = System.nanoTime() + 3_000_000_000L
    while (!predicate()) {
        check(System.nanoTime() < deadline) { label }
        Thread.sleep(1)
    }
}

private fun verifyLegacyHost(blocks: List<ByteArray>, rate: Int, expected: List<Observation>) {
    val host = IqPacketHost(Rs41IqDecoder(runtime))
    host.beginSource(SOURCE)
    host.setEnabled(true)
    try {
        var at = 0L
        val ticket = host.ticket()
        for (block in blocks) {
            val count = block.size / 2
            check(host.offer(SOURCE, ticket, block, count, at, rate, CENTER))
            host.poll()
            at += count
            LockSupport.parkNanos(count * 1_000_000_000L / rate)
        }
        host.endSource(SOURCE, true)
        waitUntil("portable worker EOF") {
            host.poll()
            host.snapshot().status == "Complete"
        }
        val snapshot = host.snapshot()
        check(snapshot.reports.map {
            observe((it as Rs41PacketReport).event)
        } == expected.map { it.copy(utc = null) })
        check(snapshot.dropped == 0L && snapshot.evicted == 0L)
        val telemetry = checkNotNull(snapshot.iq?.worker)
        println("PASS app portable worker rate=$rate frames=${snapshot.reports.size} " +
            "drops=${snapshot.dropped} workerCpu/input=${telemetry.cpuNanos / 1e9 / (at.toDouble() / rate)}")
    } finally {
        host.setEnabled(false)
    }
}

private enum class Transition { Retune, Disable, Stop }

private fun transition(bytes: ByteArray, change: Transition) {
    val rate = 1_024_000
    Session(rate, CENTER).use { s ->
        val inFlight = CountDownLatch(1)
        val release = CountDownLatch(1)
        val route = s.route(rate) { events ->
            if (inFlight.count != 0L && events.any { it is PacketOutput.Data }) {
                inFlight.countDown()
                check(release.await(4, TimeUnit.SECONDS))
            }
        }
        try {
            route.start()
            check(route.awaitReady())
            val head = bytes.copyOf(rate * 2 * 4 / 5)
            s.feed(chunks(head, ordinary), rate, CENTER)
            check(inFlight.await(2, TimeUnit.SECONDS))
            when (change) {
                Transition.Stop -> route.stop()
                Transition.Disable -> {
                    s.host.setEnabled(false)
                    route.signalControl()
                }
                Transition.Retune -> {
                    // Two transitions while a copied old-epoch batch is in publication.
                    s.host.invalidate("Retune 1")
                    s.generation.set(1)
                    s.currentCenter.set(CENTER - 5_000)
                    s.host.invalidate("Retune 2")
                    s.generation.set(2)
                    s.currentCenter.set(CENTER + 10_000)
                    route.signalControl()
                }
            }
            release.countDown()
            if (change == Transition.Retune) {
                val newCenter = s.currentCenter.get()
                waitUntil("retuned RS41 attachment") {
                    route.summary?.contains("active=true rate=$rate center=$newCenter") == true
                }
                // The same centered baseband models a second source tuned to a new sonde.
                val blocks = chunks(bytes, ordinary)
                val through = s.feed(blocks, rate, newCenter, gen = 2)
                check(route.finish(PoolRoute.Fence(2, through)))
                val reports = s.host.snapshot().reports.map { (it as Rs41PacketReport).event }
                check(reports.all { it.source.hardwareCenterHz == newCenter })
                check(reports.map(::observe) == portable(blocks, rate, newCenter).first)
            } else {
                if (change == Transition.Disable) {
                    waitUntil("disabled RS41 attachment") { route.summary?.contains("active=false") == true }
                } else route.awaitClosed()
                check(s.host.snapshot().reports.isEmpty())
            }
            check(s.errors.isEmpty()) { s.errors.toString() }
            println("PASS $change rejects copied report before host publication")
        } finally {
            release.countDown()
            route.stop()
            route.awaitClosed()
        }
    }
}

private fun verifyOverflow(bytes: ByteArray, native: Boolean = false) {
    val rate = if (native) NATIVE_RATE else 1_024_000
    val width = if (native) 4 else 2
    val cut = rate * 3 / 10
    val blocked = CountDownLatch(1)
    val release = CountDownLatch(1)
    Session(rate, CENTER).use { session ->
        val route = session.route(rate, queueBlocks = 4) {
            if (blocked.count != 0L) {
                blocked.countDown()
                check(release.await(4, TimeUnit.SECONDS))
            }
        }
        try {
            route.start()
            check(route.awaitReady())
            session.feed(chunks(bytes.copyOfRange(0, cut * width), ordinary, bytesPerComplex = width), rate, CENTER, nativeCs16 = native)
            check(blocked.await(2, TimeUnit.SECONDS))
            release.countDown()
            waitUntil("overflow epoch retired old batches") {
                route.summary?.let {
                    stat(it, "outputDrop") > 0 && stat(it, "staleBatches") > 0
                } == true
            }
            val tail = chunks(bytes.copyOfRange(cut * width, bytes.size), ordinary, bytesPerComplex = width)
            val through = session.feed(tail, rate, CENTER, startIndex = cut.toLong(), nativeCs16 = native)
            check(route.finish(PoolRoute.Fence(0, through))) { "${session.errors} ${route.summary}" }
            val messages = session.accepted.filterIsInstance<PacketOutput.Data>()
                .map { observe((it.report as Rs41PacketReport).event) }
            if (native) {
                val fields = File(fixtures, "clean-2048000.oracle.tsv").readLines().last().split('	')
                check(messages.single().let { it.serial == fields[0] && it.frameNumber == fields[1].toInt() })
            } else {
                val expected = portable(tail, rate, CENTER, startIndex = cut.toLong()).first
                check(expected.size == 1 && messages == expected)
            }
            check(session.accepted.count { it == PacketOutput.End } == 1)
            val summary = checkNotNull(route.summary)
            check(stat(summary, "outputDrop") > 0 && stat(summary, "poolSkip") == 0L)
            val stats = poolSnapshot(session.handle)
            check(stats[3] == 0L && stats[6] == 0L && stats[8] == 0L)
            println("PASS ring overflow gates partial first frame and recovers next once, " +
                "producerDrops=${stats[3]} audioSkips=${stats[6]} spectrumSkips=${stats[8]} $summary")
        } finally {
            release.countDown()
            route.stop()
            route.awaitClosed()
        }
    }
}

private fun verifyDiscriminator(blocks: List<ByteArray>, rate: Int) {
    Session(rate, CENTER).use { session ->
        val handle = Rs41PoolNative.attach(session.handle, rate, CENTER, 2)
        try {
            val signal = Rs41PoolNative.waitSignal(handle)
            val timing = LongArray(6)
            val samples = DoubleArray(Rs41IqEngine.MAX_DISCRIMINATOR_SAMPLES)
            val offsets = IntArray(samples.size)
            var first = 0L
            var peakRaw = 0.0
            var peakCircular = 0.0
            var energy = 0.0
            var wraps = 0L
            var compared = 0L
            var zero = 0
            PortableRs41Frontend(rate).use { legacy ->
                for (block in blocks) {
                    val count = block.size / 2
                    check(Wp1Native.push(session.handle, block, count, false, first, CENTER, 0, false))
                    val expected = legacy.process(block, count)
                    val deadline = System.nanoTime() + 3_000_000_000
                    var actual: Int
                    while (true) {
                        val before = PoolOutputWait.sequence(signal)
                        actual = Rs41PoolNative.read(handle, samples, offsets, timing)
                        if (actual >= 0) break
                        check(System.nanoTime() < deadline)
                        PoolOutputWait.waitForChange(signal, before, 10)
                    }
                    check(actual == expected.count && timing[4] == first && timing[5] == first + count)
                    if (actual == 0) ++zero
                    for (i in 0 until actual) {
                        check(offsets[i] == expected.offsets[i])
                        val rawError = abs(samples[i] - expected.samples[i])
                        peakRaw = maxOf(peakRaw, rawError)
                        val circularError = if (rawError <= PI) rawError else {
                            ++wraps
                            2 * PI - rawError
                        }
                        peakCircular = maxOf(peakCircular, circularError)
                        energy += circularError * circularError
                        ++compared
                    }
                    first += count
                }
            }
            waitUntil("native discriminator fence") { Rs41PoolNative.reached(handle, 0, first) }
            val stats = LongArray(15)
            Rs41PoolNative.stats(handle, stats)
            check(stats[2] == 0L && stats[10] == 0L && zero > 0)
            check(peakCircular <= 1e-5) { "Peak circular discriminator error $peakCircular" }
            println("PASS discriminator rate=$rate values=$compared zeroOutputBlocks=$zero " +
                "offsetDeltaComplex=0 wraps=$wraps peakRawRad=$peakRaw " +
                "peakCircularRad=$peakCircular rmsCircularRad=${sqrt(energy / compared)}")
        } finally {
            Rs41PoolNative.retire(handle)
            try {
                check(Rs41PoolNative.detach(handle))
            } finally {
                Rs41PoolNative.release(handle)
            }
        }
    }
}

fun main(args: Array<String>) {
    if (args.firstOrNull() == "--matrix") {
        val clock = args[1].toInt()
        val width = args[3].toInt()
        val input = chunks(File(args[2]).readBytes(), intArrayOf(width))
        Session(clock, CENTER, width).use { session ->
            val route = session.route(clock)
            try {
                route.start()
                check(route.awaitReady())
                val end = session.feed(input, clock, CENTER)
                check(route.finish(PoolRoute.Fence(0, end))) {
                    "${session.errors} ${route.summary}"
                }
                check(session.errors.isEmpty())
                for (value in session.accepted.filterIsInstance<PacketOutput.Data>()) {
                    val event = (value.report as Rs41PacketReport).event
                    val wire =
                        event.frame.copyCorrectedBytes().joinToString("") {
                            "%02x".format(it.toInt() and 255)
                        }
                    println("FRAME $wire ${event.signalSampleTwice / 2}")
                }
                val stats = checkNotNull(route.summary)
                check(stat(stats, "poolSkip") == 0L && stat(stats, "outputDrop") == 0L) { stats }
                println("STATS $stats")
            } finally {
                route.stop()
                route.awaitClosed()
            }
        }
        return
    }
    if (args.size == 2 && args[0] == "--native2m") {
        native2MHz(File(args[1]).readBytes())
        return
    }
    for (file in fixtures.listFiles()!!.filter { it.extension == "cu8" }.sortedBy { it.name }) {
        val rate = if ("2048000" in file.name) 2_048_000 else 1_024_000
        val bytes = file.readBytes()
        val normal = chunks(bytes, ordinary)
        val (reference, _) = portable(normal, rate, CENTER)
        val timings = List(3) { portable(normal, rate, CENTER).second }.sorted()
        val gold = File(fixtures, "${file.nameWithoutExtension}.oracle.tsv").readLines()
            .map { it.split('\t') }
        check(reference.map { it.serial to it.frameNumber } == gold.map { it[0] to it[1].toInt() })
        val correctedGold = File(fixtures, "published.hex").readLines().map { line ->
            val received = line.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            // The published extended frame includes two known parity errors.
            checkNotNull(Rs41Protocol.decode(received)).copyCorrectedBytes().toList()
        }
        check(reference.map { it.corrected } == correctedGold)
        check(portable(chunks(bytes, irregular), rate, CENTER).first == reference)
        compare(file.name, normal, rate, CENTER, reference, timings[1])
        verifyLegacyHost(normal, rate, reference)
        val fragmented = chunks(bytes, irregular)
        compare("${file.name}/fragmented", fragmented, rate, CENTER, reference, timings[1])
        verifyDiscriminator(fragmented, rate)
        val cut = rate * 3 / 10 // Split the first 320-byte frame, which starts at 0.10 s.
        val split = chunks(bytes, irregular, cut)
        val (expected, ratio) = portable(split, rate, CENTER, cut)
        check(expected.size == 1 && expected.single().frameNumber == reference.last().frameNumber)
        compare("${file.name}/mid-frame-gap", split, rate, CENTER, expected, ratio, cut = cut)
        if (file.name.startsWith("clean")) {
            compare("${file.name}/derived-CS16", normal, rate, CENTER, reference, timings[1], cs16 = true)
        }
        if (file.name == "clean-1024000.cu8") {
            val through = (reference.last().first + 1).toInt()
            val endingOnFrame = chunks(bytes.copyOfRange(0, through * 2), ordinary)
            compare("${file.name}/EOF-on-frame", endingOnFrame, rate, CENTER, reference, timings[1])
        }
    }
    val clean = File(fixtures, "clean-1024000.cu8").readBytes()
    verifyOverflow(clean)
    for (change in Transition.entries) transition(clean, change)
}

private fun nativeReplay(
    bytes: ByteArray, widths: IntArray, cut: Int? = null, unlocated: Boolean = false,
): List<Observation> = Session(NATIVE_RATE, CENTER, widths.max()).use { session ->
    val route = session.route(NATIVE_RATE)
    try {
        route.start()
        check(route.awaitReady())
        val blocks = chunks(bytes, widths, cut, bytesPerComplex = 4)
        val through = session.feed(
            blocks, NATIVE_RATE, CENTER, cut = if (unlocated) null else cut, startIndex = NATIVE_START,
            nativeCs16 = true, unlocatedAt = if (unlocated) cut else null,
        )
        check(route.finish(PoolRoute.Fence(0, through))) { "${session.errors} ${route.summary}" }
        val events = session.accepted.toList()
        check(events.count { it == PacketOutput.End } == 1 && events.last() == PacketOutput.End)
        val reports = events.filterIsInstance<PacketOutput.Data>().map { (it.report as Rs41PacketReport).event }
        check(reports.all { it.source.sampleRate == NATIVE_RATE && it.source.hardwareCenterHz == CENTER })
        val summary = checkNotNull(route.summary)
        for (counter in listOf("outputDrop", "poolSkip", "rejectedInput", "staleBatches", "staleReports"))
            check(stat(summary, counter) == 0L) { summary }
        check(stat(summary, "missingComplex") == if (cut != null && !unlocated) 123L else 0L)
        check(stat(summary, "unlocated") == if (unlocated) 1L else 0L)
        check(events.count { it is PacketOutput.Gap } == if (cut == null) 1 else 2)
        if (cut == null) {
            // Independent count: last ordinal whose containing source sample is within the input.
            val samples = bytes.size / 4
            val expected = (((samples + 1L) * 4 - 1) / 125 - 1).coerceAtLeast(0)
            check(stat(summary, "discriminatorSamples") == expected) { summary }
        }
        check(session.errors.isEmpty()) { session.errors.toString() }
        val pool = poolSnapshot(session.handle)
        check(pool[3] == 0L && pool[4] == 0L && pool[6] == 0L && pool[8] == 0L)
        val duration = bytes.size / 4.0 / NATIVE_RATE
        val ratio = (stat(summary, "workerCpuNs") + stat(summary, "readerCpuNs")) / 1e9 / duration
        println("PASS native2m widths=${widths.contentToString()} origin=$NATIVE_START cut=$cut " +
            "poolCpu/input=$ratio producerDrops=${pool[3]} reports=${reports.map { it.observedSample }} $summary")
        reports.map(::observe)
    } finally {
        route.stop()
        route.awaitClosed()
    }
}

private fun native2MHz(bytes: ByteArray) {
    val file = File(fixtures, "clean-2048000.cu8")
    val legacy = portable(chunks(file.readBytes(), ordinary), 2_048_000, CENTER).first
    val regular = nativeReplay(bytes, ordinary)
    check(regular.size == 2)
    check(regular == nativeReplay(bytes, intArrayOf(4032)))
    check(regular == nativeReplay(bytes, irregular))
    val lastTick = (regular.maxOf { it.first } - NATIVE_START).toInt()
    check(regular == nativeReplay(bytes.copyOf((lastTick + 1) * 4), intArrayOf(4032)))
    val timing = regular.zip(legacy).map { (actual, expected) ->
        check(actual == expected.copy(first = actual.first, correctedTwice = actual.correctedTwice, utc = actual.utc))
        val nominal = expected.correctedTwice * 125 / 128
        abs(actual.correctedTwice - 2 * NATIVE_START - nominal) / 2.0
    }
    check(timing.max() <= NATIVE_RATE / 4800.0) { timing.toString() }
    val waveEnds = regular.zip(listOf(200_000L, 2_200_000L)).map { (frame, start) ->
        val lastBitEnd = start + frame.received.size * 8 * (NATIVE_RATE / 4800.0)
        abs(frame.correctedTwice / 2.0 - NATIVE_START - lastBitEnd)
    }
    check(waveEnds.max() <= NATIVE_RATE / 4800.0) { waveEnds.toString() }
    println("PASS RS41 max signal delta vs scaled CU8 clock=" + timing.max() +
        " and synthesized last-bit end=" + waveEnds.max())
    verifyOverflow(bytes, native = true)

    val cut = NATIVE_RATE * 3 / 10
    val known = nativeReplay(bytes, intArrayOf(4032), cut)
    val unlocated = nativeReplay(bytes, intArrayOf(4032), cut, unlocated = true)
    check(known.size == 1 && unlocated.size == known.size)
    check(known.zip(unlocated).all { (a, b) ->
        a == b.copy(first = b.first + 123, correctedTwice = b.correctedTwice + 246, utc = a.utc)
    })
}
