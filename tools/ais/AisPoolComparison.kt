package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.ais.*
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.math.*

private const val SOURCE = "receiver-ais-host"
private const val CENTER = 162_000_000L
private const val UTC_ZERO = 1_777_000_000_000L
private const val BLOCK = 16_384
private const val NATIVE_RATE = 2_000_000
private const val NATIVE_START = 73_001L
private val cpu = ManagementFactory.getThreadMXBean()
private val fixtures = File("core/src/test/resources/decoders/ais")
private val ordinary = intArrayOf(BLOCK)
private val irregular = intArrayOf(1, 3, 257, BLOCK, 8191, 31, 127)
private val runtime = object : IqWorkerRuntime {
    override fun cpuNanos(): Long? = cpu.currentThreadCpuTime.takeIf { it >= 0 }
}

private data class Observation(
    val channel: AisChannel, val wire: String, val report: AisReport,
    val first: Long, val correctedTwice: Long, val utc: Long?, val offset: Long,
)

private fun observe(event: AisEvent.Message): Observation = Observation(
    event.channel, event.message.copyWire().joinToString("") { "%02x".format(it.toInt() and 255) },
    event.report, event.observedSample, event.signalSampleTwice, event.receptionUtcMillis,
    event.channelOffsetHz,
)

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

private fun adapter(
    blocks: List<ByteArray>, rate: Int, center: Long, cut: Int? = null,
): Pair<List<Observation>, Double> {
    val source = AisIqSource(SOURCE, "adapter", rate, center, UTC_ZERO)
    val events = mutableListOf<AisEvent.Message>()
    var at = 0
    val start = cpu.currentThreadCpuTime
    AisIqEngine().use { engine ->
        for (block in blocks) {
            val first = at.toLong() + if (cut != null && at >= cut) 123L else 0L
            events += engine.process(block, block.size / 2, first, source)
                .filterIsInstance<AisEvent.Message>()
            at += block.size / 2
        }
        events += engine.finishRecovery().filterIsInstance<AisEvent.Message>()
        check(engine.finish().nextSample == at.toLong() + if (cut == null) 0L else 123L)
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

private fun recenter(data: ByteArray, rate: Int, center: Long): ByteArray {
    val shifted = ByteArray(data.size)
    val angle = -2 * Math.PI * (center - CENTER) / rate
    val c = cos(angle)
    val s = sin(angle)
    var r = 1.0
    var i = 0.0
    for (n in data.indices step 2) {
        val x = (data[n].toInt() and 255) - 127.5
        val y = (data[n + 1].toInt() and 255) - 127.5
        shifted[n] = (127.5 + x * r - y * i).roundToInt().coerceIn(0, 255).toByte()
        shifted[n + 1] = (127.5 + y * r + x * i).roundToInt().coerceIn(0, 255).toByte()
        val next = r * c - i * s
        i = i * c + r * s
        r = next
    }
    return shifted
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
    private val decoder = AisIqDecoder()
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

    fun route(rate: Int, beforePublish: (List<PacketOutput>) -> Unit = {}) = AisPoolRoute(
        SOURCE, UTC_ZERO, handle, poolSnapshot(handle)[0].toInt(),
        selection = {
            val ticket = host.ticket()
            val hz = currentCenter.get()
            if (host.wants(SOURCE, ticket) && AisIqEngine.acceptsPool(rate, hz))
                AisPoolRoute.Selection(ticket, rate, hz) else null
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
        for (block in blocks) {
            val count = block.size / if (nativeCs16) 4 else 2
            val first = startIndex + at + if (cut != null && at >= cut) 123L else 0L
            check(Wp1Native.push(handle, if (cs16) toCs16(block) else block, count, cs16 || nativeCs16,
                first, center, gen, at == unlocatedAt)) { "Producer drop at $first" }
            at += count
            LockSupport.parkNanos(maxOf(400_000L, count * 1_000_000_000L / rate))
        }
        return startIndex + at + if (cut == null) 0L else 123L
    }

    override fun close() = Wp1Native.close(handle)
}

private fun compare(
    name: String, blocks: List<ByteArray>, rate: Int, center: Long,
    expected: List<Observation>, adapterRatio: Double, cut: Int? = null, cs16: Boolean = false,
) {
    Session(rate, center).use { s ->
        val route = s.route(rate)
        try {
            route.start()
            check(route.awaitReady())
            val through = s.feed(blocks, rate, center, cut = cut, cs16 = cs16)
            check(route.finish(PoolRoute.Fence(0, through))) { "${s.errors} ${route.summary}" }
            val events = s.accepted.toList()
            val messages = events.filterIsInstance<PacketOutput.Data>().map { (it.report as AisPacketReport).event }
            val actual = messages.map(::observe)
            check(actual == expected) {
                "$name actual=${actual.map { it.channel to it.first }} expected=${expected.map { it.channel to it.first }}"
            }
            check(s.host.snapshot().reports.map { observe((it as AisPacketReport).event) } == expected)
            check(s.host.snapshot().status == "Complete" && events.last() == PacketOutput.End)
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
                "timingDeltaComplex=0 adapterCpu/input=$adapterRatio poolCpu/input=$pooled " +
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

private fun verifyRawHost(blocks: List<ByteArray>, rate: Int, expected: List<Observation>) {
    val host = IqPacketHost(AisIqDecoder(runtime))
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
        waitUntil("adapter worker EOF") {
            host.poll()
            host.snapshot().status == "Complete"
        }
        val snapshot = host.snapshot()
        check(snapshot.reports.map {
            observe((it as AisPacketReport).event)
        } == expected.map { it.copy(utc = null) })
        check(snapshot.dropped == 0L && snapshot.evicted == 0L)
        val telemetry = checkNotNull(snapshot.iq?.worker)
        println("PASS app adapter worker rate=$rate frames=${snapshot.reports.size} " +
            "drops=${snapshot.dropped} workerCpu/input=${telemetry.cpuNanos / 1e9 / (at.toDouble() / rate)}")
    } finally {
        host.setEnabled(false)
    }
}

private enum class Transition { Retune, Disable, Stop }

private fun transition(bytes: ByteArray, change: Transition, native: Boolean = false) {
    val rate = if (native) NATIVE_RATE else 1_024_000
    val width = if (native) 4 else 2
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
            val head = bytes.copyOf(rate / 6 * width)
            s.feed(chunks(head, ordinary, bytesPerComplex = width), rate, CENTER, nativeCs16 = native)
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
                waitUntil("retuned AIS attachment") {
                    route.summary?.contains("active=true rate=$rate center=$newCenter") == true
                }
                // At +10 kHz both native AIS channels still fit the RF plan.
                val shifted = if (native) recenterNative(bytes, newCenter) else recenter(bytes, rate, newCenter)
                val blocks = chunks(shifted, ordinary, bytesPerComplex = width)
                val through = s.feed(blocks, rate, newCenter, gen = 2, nativeCs16 = native)
                check(route.finish(PoolRoute.Fence(2, through)))
                val reports = s.host.snapshot().reports.map { (it as AisPacketReport).event }
                check(reports.all { it.source.hardwareCenterHz == newCenter })
                if (native) {
                    check(reports.size == 18 && reports.groupingBy { it.channel }.eachCount().values.all { it == 9 })
                } else check(reports.map(::observe) == adapter(blocks, rate, newCenter).first)
            } else {
                if (change == Transition.Disable) {
                    waitUntil("disabled AIS attachment") { route.summary?.contains("active=false") == true }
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

private fun sensitivity() {
    for (rate in listOf(1_024_000, 2_048_000)) {
        val input = File(fixtures, "dual-$rate.cu8").readBytes()
        for (levelDb in listOf(-12, -24, -36)) {
            val scale = 10.0.pow(levelDb / 20.0)
            val noise = java.util.Random(641)
            val attenuated = ByteArray(input.size) { index ->
                val sample = (input[index].toInt() and 255) - 127.5
                (127.5 + sample * scale + noise.nextGaussian() * 1.5)
                    .roundToInt().coerceIn(0, 255).toByte()
            }
            val blocks = chunks(attenuated, ordinary)
            val (reference, ratio) = adapter(blocks, rate, CENTER)
            compare("sensitivity-${levelDb}dB", blocks, rate, CENTER, reference, ratio)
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
                    val event = (value.report as AisPacketReport).event
                    val x = observe(event)
                    println("FRAME ${x.channel.nmea}:${x.wire} ${x.correctedTwice / 2}")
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
    if (args.size == 2 && args[0] == "--live") {
        val blocks = chunks(File(args[1]).readBytes(), ordinary)
        val expected = adapter(blocks, 1024000, CENTER)
        compare("live capture", blocks, 1024000, CENTER, expected.first, expected.second)
        return
    }
    if("--recovery" in args) {
        for(name in listOf("weak-offset","bad-crc")) {
            val data=File(fixtures,"recovery/$name.cu8").readBytes()
            for(widths in listOf(ordinary,irregular)) {
                val blocks=chunks(data,widths);val expected=adapter(blocks,1024000,CENTER)
                check(expected.first.size==if(name=="weak-offset")4 else 0)
                compare("recovery/$name",blocks,1024000,CENTER,expected.first,expected.second)
                compare("recovery/$name/CS16",blocks,1024000,CENTER,expected.first,expected.second,cs16=true)
            }
        }
        val blocks=chunks(File(fixtures,"recovery/weak-offset.cu8").readBytes().copyOf(322944*2),ordinary)
        val expected=adapter(blocks,1024000,CENTER)
        check(expected.first.size==4)
        compare("finite recovery EOF",blocks,1024000,CENTER,expected.first,expected.second)
        return
    }

    if (args.size == 2 && args[0] == "--native2m") {
        native2MHz(File(args[1]).readBytes())
        return
    }
    if ("--sensitivity" in args) {
        sensitivity()
        return
    }
    val wire = File(fixtures, "expected-wire.tsv").readLines().map {
        it.split('\t').let { fields -> "${fields[0]}:${fields[1]}" }
    }.sorted()
    for (file in fixtures.listFiles()!!.filter { it.extension == "cu8" }.sortedBy { it.name }) {
        val rate = if ("2048000" in file.name) 2_048_000 else 1_024_000
        val bytes = file.readBytes()
        val normal = chunks(bytes, ordinary)
        val expectedWire = wire.filter { !file.name.startsWith("only-") || it[0] == file.name[5] }
        val reference = adapter(normal, rate, CENTER).first
        val timings = List(3) { adapter(normal, rate, CENTER).second }.sorted()
        check(reference.map { "${it.channel.nmea}:${it.wire}" }.sorted() == expectedWire)
        check(adapter(chunks(bytes, irregular), rate, CENTER).first == reference)
        compare(file.name, normal, rate, CENTER, reference, timings[1])
        compare("${file.name}/fragmented", chunks(bytes, irregular), rate, CENTER, reference, timings[1])
        if (file.name.startsWith("dual")) {
            verifyRawHost(normal, rate, reference)
            for (center in listOf(CENTER - 10_000, CENTER + 10_000)) {
                val shifted = chunks(recenter(bytes, rate, center), ordinary)
                val (expected, ratio) = adapter(shifted, rate, center)
                check(expected.map { "${it.channel.nmea}:${it.wire}" }.sorted() == expectedWire)
                compare("${file.name}/shifted", shifted, rate, center, expected, ratio)
            }
            compare("${file.name}/derived-CS16", normal, rate, CENTER, reference, timings[1], cs16 = true)
            val cut = rate * 11 / 100 // first burst starts at 0.10 s, cut through its frame
            val split = chunks(bytes, irregular, cut)
            val (expected, ratio) = adapter(split, rate, CENTER, cut)
            check(expected.size in 1 until reference.size && expected.all { it.first > cut + 123 })
            compare("${file.name}/mid-frame-gap", split, rate, CENTER, expected, ratio, cut = cut)
        }
    }
    val dual = File(fixtures, "dual-1024000.cu8").readBytes()
    for (change in Transition.entries) transition(dual, change)
}

private fun recenterNative(bytes: ByteArray, center: Long): ByteArray {
    val input = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    val output = java.nio.ByteBuffer.allocate(bytes.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    repeat(bytes.size / 4) { n ->
        val angle = -2 * PI * (center - CENTER) * n / NATIVE_RATE
        val real = input.short.toDouble()
        val imag = input.short.toDouble()
        output.putShort((real * cos(angle) - imag * sin(angle)).roundToInt().coerceIn(-32768, 32767).toShort())
        output.putShort((real * sin(angle) + imag * cos(angle)).roundToInt().coerceIn(-32768, 32767).toShort())
    }
    return output.array()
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
        val reports = events.filterIsInstance<PacketOutput.Data>().map { (it.report as AisPacketReport).event }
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
            val expected = (((samples + 1L) * 2 - 1) / 125 - 1).coerceAtLeast(0)
            check(stat(summary, "levels/ch") == expected) { summary }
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
    val file = File(fixtures, "dual-2048000.cu8")
    val legacy = adapter(chunks(file.readBytes(), ordinary), 2_048_000, CENTER).first
    val byWire = legacy.associateBy { it.channel to it.wire }
    val regular = nativeReplay(bytes, ordinary)
    check(regular.size == 18 && regular.map { it.channel }.toSet() == AisChannel.entries.toSet())
    check(regular == nativeReplay(bytes, intArrayOf(4032)))
    check(regular == nativeReplay(bytes, irregular))
    val lastTick = (regular.maxOf { it.first } - NATIVE_START).toInt()
    check(regular == nativeReplay(bytes.copyOf((lastTick + 1) * 4), intArrayOf(4032)))
    val expected = File(fixtures, "expected-wire.tsv").readLines().map {
        it.split('	').let { fields -> fields[0] + ":" + fields[1] }
    }.sorted()
    check(regular.map { it.channel.nmea + ":" + it.wire }.sorted() == expected)
    val timing = regular.map {
        val nominal = byWire.getValue(it.channel to it.wire).correctedTwice * 125 / 128
        abs(it.correctedTwice - 2 * NATIVE_START - nominal) / 2.0
    }
    check(timing.max() <= NATIVE_RATE / 9600.0) { timing.toString() }
    println("PASS AIS max signal delta vs scaled dual-channel waveform clock=" + timing.max())
    transition(bytes, Transition.Retune, native = true)

    val cut = NATIVE_RATE * 11 / 100
    val known = nativeReplay(bytes, intArrayOf(4032), cut)
    val unlocated = nativeReplay(bytes, intArrayOf(4032), cut, unlocated = true)
    check(known.size == 16 && unlocated.size == known.size)
    check(known.zip(unlocated).all { (a, b) ->
        a == b.copy(first = b.first + 123, correctedTwice = b.correctedTwice + 246, utc = a.utc)
    })
}
