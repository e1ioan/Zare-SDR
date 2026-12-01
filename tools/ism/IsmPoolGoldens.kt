package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.ism.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.util.Random
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs
import kotlin.math.roundToInt

private const val SOURCE = "receiver-ism-host"
private const val CENTER = 433_920_000L
private const val RATE = 1_024_000
private const val UTC = 1_777_000_000_000L
private const val BLOCK = 16_384
private val fixtures = File("core/src/test/resources/decoders/ism")
private val ordinary = intArrayOf(BLOCK)
private val irregular = intArrayOf(1, 3, 257, 16_383, 8191, 7, 127)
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

private const val NATIVE_RATE = 2_000_000
private const val NATIVE_START = 73_001L

private class Session(
    val rate: Int,
    val center: Long = CENTER,
    val utc: Long? = UTC,
    blockComplex: Int = BLOCK,
) : AutoCloseable {
    val accepted = ConcurrentLinkedQueue<PacketOutput>()
    val targets = ReceivedTargetRepository()
    val errors = ConcurrentLinkedQueue<String>()
    val generation = AtomicInteger()
    val currentCenter = AtomicLong(center)
    val historyAtGap = ConcurrentLinkedQueue<Int>()
    val host = IqPacketHost(IsmIqDecoder()) { _, event ->
        if (event is PacketOutput.Gap)
            historyAtGap.add(targets.sensors.value.singleOrNull()?.history?.size ?: 0)
        targets.event("ism", event)
        targets.publish()
        accepted.add(event)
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
    ) = IsmPoolRoute(
        SOURCE, utc, handle, queueBlocks,
        selection = {
            val ticket = host.ticket()
            val hz = currentCenter.get()
            if (host.wants(SOURCE, ticket) && IsmIqEngine.acceptsPool(rate, hz))
                IsmPoolRoute.Selection(ticket, rate, hz) else null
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
        gapAt: Int? = null, unlocated: Boolean = false,
    ): Long {
        var at = 0
        var block = 0
        val width = if (rate == NATIVE_RATE) 4 else 2
        val total = bytes.size / width
        while (at < total) {
            val limit = if (gapAt != null && at < gapAt) gapAt else total
            val count = minOf(widths[block++ % widths.size], limit - at)
            val first = startIndex + at + if (!unlocated && gapAt != null && at >= gapAt) 123 else 0
            check(Wp1Native.push(handle, bytes.copyOfRange(at * width, (at + count) * width),
                count, width == 4, first, currentCenter.get(), generation.get(), unlocated && at == gapAt)) {
                "Producer drop at $first"
            }
            at += count
            if (at < total) LockSupport.parkNanos(maxOf(900_000L, count * 1_000_000_000L / rate))
        }
        return startIndex + total + if (gapAt == null || unlocated) 0 else 123
    }

    fun readings() = accepted.filterIsInstance<PacketOutput.Data>().map { (it.report as IsmPacketReport).event }

    fun assertComplete() {
        check(errors.isEmpty()) { errors.toString() }
        check(accepted.last() == PacketOutput.End && accepted.count { it == PacketOutput.End } == 1)
        check(host.snapshot().reports.map { (it as IsmPacketReport).event } == readings())
        check(host.snapshot().status == "Complete" && targets.state.value.isEmpty())
        check(poolStats().let { it[3] == 0L && it[4] == 0L && it[6] == 0L && it[8] == 0L })
    }

    override fun close() = Wp1Native.close(handle)
}

private data class Decoded(val reports: List<IsmEvent.Reading>, val summary: String)

private fun decode(
    name: String, bytes: ByteArray, rate: Int, widths: IntArray = ordinary, gapAt: Int? = null,
    utc: Long? = UTC, center: Long = CENTER, startIndex: Long = 0, unlocated: Boolean = false,
): Decoded = Session(rate, center, utc, widths.max()).use { session ->
    val route = session.route(queueBlocks = maxOf(48, dev.carpathian.sdr.core.ProcessingRates.queueBlocks(rate, widths.max())))
    try {
        route.start()
        check(route.awaitReady())
        val through = session.feed(bytes, widths, startIndex = startIndex, gapAt = gapAt, unlocated = unlocated)
        check(route.finish(PoolRoute.Fence(0, through))) { "${session.errors} ${route.summary}" }
        session.assertComplete()
        val summary = checkNotNull(route.summary)
        for (counter in listOf("outputDrop", "poolSkip", "rejectedInput", "staleBatches", "staleReports"))
            check(stat(summary, counter) == 0L) { summary }
        check(stat(summary, "missingComplex") == if (gapAt == null || unlocated) 0L else 123L)
        check(stat(summary, "unlocated") == if (unlocated) 1L else 0L)
        check(session.accepted.count { it is PacketOutput.Gap } == if (gapAt == null) 1 else 2)
        val reports = session.readings()
        for (event in reports) {
            check(event.source.sourceId == SOURCE && event.source.segmentId.startsWith("$SOURCE-pool-0-"))
            check(event.source.sampleRate == rate && event.source.hardwareCenterHz == center)
            check(event.source.sampleZeroUtcMillis == utc)
            val ticks = event.signalSampleTwice - 2 * event.observedSample
            if (rate % 256_000 == 0) {
                check(ticks == -16L * (rate / 256_000))
            } else {
                // Rational FIR delay is ceil(24 source ticks per output interval).
                // The floor grid leaves a phase in [0, 1) original sample before rounding.
                val delay = (24L * rate + 255_999) / 256_000
                check(ticks in -2 * delay..(-2 * delay + 2))
            }
            val corrected = event.signalSampleTwice / 2
            check(event.source.utcMillis(corrected) == utc?.plus(corrected * 1000 / rate))
        }
        val inputSeconds = bytes.size / (if (rate == NATIVE_RATE) 4.0 else 2.0) / rate
        val worker = stat(summary, "workerCpuNs")
        val reader = stat(summary, "readerCpuNs")
        val ratio = if (worker >= 0 && reader >= 0) (worker + reader) / 1e9 / inputSeconds else Double.NaN
        println("$name rate=$rate pooledCpu/input=$ratio producerDrops=0 peerSkips=0 $summary")
        for (event in reports) println(
            "  ${event.reading.model} id=${event.reading.deviceId} bits=${event.reading.bits.hex} " +
                "bitCount=${event.reading.bits.bitCount} observed=${event.observedSample} " +
                "correctedTwice=${event.signalSampleTwice} utc=${event.source.utcMillis(event.signalSampleTwice / 2)}"
        )
        Decoded(reports, summary)
    } finally {
        route.stop()
        route.awaitClosed()
    }
}

private class Wave(private val rate: Int) {
    private val bytes = ByteArrayOutputStream()
    val through: Int get() = bytes.size() / if (rate == NATIVE_RATE) 4 else 2
    var lastFall = 0
        private set

    fun segment(us: Int, high: Boolean = false) {
        repeat((us * rate.toDouble() / 1e6).roundToInt()) {
            if (rate == NATIVE_RATE) {
                val amplitude = if (high) 18_000 else 0
                bytes.write(amplitude and 255)
                bytes.write(amplitude shr 8)
                bytes.write(0)
                bytes.write(0)
            } else {
                bytes.write(if (high) 198 else 128)
                bytes.write(128)
            }
        }
        if (high) lastFall = through
    }

    fun bytes() = bytes.toByteArray()
}

private data class Vector(val name: String, val bitCount: Int, val hex: String, val repeats: Int, val fields: List<String>) {
    fun bit(at: Int) = (hex[at / 4].digitToInt(16) and (8 shr (at % 4))) != 0
    val ppm: Boolean get() = name == "nexus" || name == "rubicson"
}

private data class Signal(val bytes: ByteArray, val lastFall: Int, val rowEnds: List<Int>)

private fun synth(vector: Vector, rate: Int, repeats: Int = vector.repeats, corrupt: Boolean = false): Signal {
    val wave = Wave(rate)
    val rowEnds = mutableListOf<Int>()
    wave.segment(20_000)
    repeat(repeats) { row ->
        val last = row == repeats - 1
        repeat(vector.bitCount) { at ->
            val bit = vector.bit(at) != (corrupt && at == vector.bitCount - 1)
            when {
                vector.ppm -> {
                    wave.segment(500, true)
                    wave.segment(if (bit) 2000 else 1000)
                }
                vector.name == "bresser" -> {
                    wave.segment(if (bit) 500 else 250, true)
                    wave.segment(if (at < vector.bitCount - 1) 300 else if (last) 2000 else 1000)
                }
                else -> {
                    wave.segment(if (bit) 500 else 1500, true)
                    wave.segment(if (at < vector.bitCount - 1) 1000 else 3000)
                }
            }
        }
        if (vector.ppm) {
            wave.segment(500, true)
            wave.segment(if (last) 6500 else 3500)
        }
        rowEnds.add(wave.through)
    }
    wave.segment(15_000)
    return Signal(wave.bytes(), wave.lastFall, rowEnds)
}

private fun expectFields(reading: IsmReading, fields: List<String>) {
    check(reading.model == fields[0] && reading.deviceId == fields[1].toInt())
    check(reading.channel == fields[2].takeUnless { it == "-" }?.toInt())
    check(abs(checkNotNull(reading.temperatureCelsius) - fields[3].toDouble()) < .0001)
    check(reading.humidityPercent == fields[4].takeUnless { it == "-" }?.toInt())
    check(reading.batteryOk == fields[5].takeUnless { it == "-" }?.let { it == "1" })
}

private fun expectWindow(event: IsmEvent.Reading, lastFall: Int, thresholdUs: Int) {
    // Independent waveform timing check. The envelope adds a short delay before
    // the crossing, and the final observation stays on the original sample grid.
    val nominal = lastFall + event.source.sampleRate.toLong() * thresholdUs / 1_000_000
    check(event.observedSample in (nominal - 32)..(nominal + 128)) {
        "pulse observation ${event.observedSample}, nominal crossing $nominal"
    }
}

private fun phoneClip(file: File) {
    val iq = file.readBytes()
    val header = ByteBuffer.wrap(iq)
    val magic = ByteArray(8).also { header.get(it) }
    check(magic.decodeToString() == "ASDRIQ02")
    check(header.int == RATE && header.long == CENTER)
    header.int
    val utc = header.long
    check(utc == 0L)
    check(header.long == (iq.size - 67) / 2L)
    val bytes = iq.copyOfRange(67, iq.size)
    val decoded = decode("phone-WH2", bytes, RATE, utc = utc).reports.single()
    expectFields(decoded.reading, listOf("Fineoffset-WH2", "42", "-", "23.4", "55", "-"))
    check(decoded.reading.integrity == IsmIntegrity.CRC8 && decoded.reading.repetitions == 1)
    check(decoded.reading.bits.bitCount == 48 && decoded.reading.bits.hex == "FF42A0EA3781")
    val lastFall = bytes.indices.last { it % 2 == 0 && bytes[it] == 198.toByte() } / 2 + 1
    expectWindow(decoded, lastFall, 1250)
    check(decoded.observedSample == 1_122_599L && decoded.signalSampleTwice == 2_245_134L)
    check(decoded.source.utcMillis(decoded.signalSampleTwice / 2) == 1_096L)
    println("PASS generated phone clip fields, raw bits, and source clock")
}

private fun allVectors(): List<Vector> = File(fixtures, "vectors.tsv").readLines().map {
    val fields = it.split('\t')
    Vector(fields[0], fields[1].toInt(), fields[2], fields[3].toInt(), fields.drop(4))
}

private fun verifyVectors(vectors: List<Vector>) {
    for (vector in vectors) {
        val rate = if (vector.name in listOf("nexus", "wh2", "wh2a")) 2_048_000 else RATE
        val signal = synth(vector, rate)
        val reading = decode("vector-${vector.name}", signal.bytes, rate, irregular).reports.single()
        val legacy = legacyReading(signal.bytes, rate)
        check(sameReading(legacy.reading, reading.reading))
        check(legacy.observedSample == reading.observedSample && legacy.signalSampleTwice == reading.signalSampleTwice)
        expectFields(reading.reading, vector.fields)
        check(reading.reading.bits.bitCount == vector.bitCount && reading.reading.bits.hex == vector.hex)
        check(reading.reading.repetitions == vector.repeats)
        val integrity = when (vector.name) {
            "nexus" -> IsmIntegrity.REPEATED_NO_CHECKSUM
            "bresser" -> IsmIntegrity.CHECKSUM
            else -> IsmIntegrity.CRC8
        }
        check(reading.reading.integrity == integrity) { reading.reading.toString() }
        expectWindow(reading, signal.lastFall, if (vector.ppm) 5500 else if (vector.name == "bresser") 1300 else 1250)
        println("PASS protocol vector ${vector.name}")
    }
}

private fun negatives(wh2: Vector, nexus: Vector) {
    val signal = synth(wh2, RATE)
    check(decode("bad-crc", synth(wh2, RATE, corrupt = true).bytes, RATE).reports.isEmpty())
    val truncated = signal.bytes.copyOfRange(0, (signal.lastFall + RATE / 4000) * 2)
    check(decode("incomplete-pulse-EOF", truncated, RATE, irregular).reports.isEmpty())
    check(decode("mid-packet-gap", signal.bytes, RATE, irregular, gapAt = RATE / 16).reports.isEmpty())
    val twoRows = synth(nexus, RATE, repeats = 2)
    check(decode("incomplete-Nexus-EOF", twoRows.bytes, RATE).reports.isEmpty())
    val threeRows = synth(nexus, RATE)
    check(decode("gap-between-Nexus-repeats", threeRows.bytes, RATE, irregular,
        gapAt = threeRows.rowEnds.first()).reports.isEmpty())
    val noise = ByteArray(BLOCK * 2 * 12).also { Random(433).nextBytes(it) }
    check(decode("noise", noise, RATE, utc = null).reports.isEmpty())
    check(decode("constant-carrier", ByteArray(noise.size) { 200.toByte() }, RATE,
        center = 433_050_000L).reports.isEmpty())
    println("PASS corrupt, incomplete, gaps between pulses/repeats, noise and carrier")
}

private fun historyAndEof(vector: Vector) {
    val signal = synth(vector, RATE)
    val spacing = ByteArray(RATE * 2 * 3 / 5) { 128.toByte() }
    val two = signal.bytes + signal.bytes + spacing + signal.bytes
    val positive = decode("history-tick-reference", signal.bytes, RATE).reports.single()
    val finalSize = (positive.observedSample + 1).toInt() * 2
    val bytes = two + signal.bytes.copyOfRange(0, finalSize)
    Session(RATE, utc = null).use { session ->
        val route = session.route()
        try {
            route.start()
            check(route.awaitReady())
            val through = session.feed(bytes, gapAt = two.size / 2)
            check(route.finish(PoolRoute.Fence(0, through))) { "${session.errors} ${route.summary}" }
            session.assertComplete()
            val reports = session.readings()
            check(reports.size == 3 && reports.last().observedSample == through - 1)
            check(reports.map { it.reading.bits.hex }.distinct() == listOf(vector.hex))
            check(reports.all { it.source.utcMillis(it.observedSample) == null })
            check(session.historyAtGap.toList() == listOf(0, 2))
            val sensor = session.targets.sensors.value.single()
            check(sensor.observations == 3L && sensor.history.size == 1)
            check(sensor.history.single().sample == through - 1)
            println("PASS duplicate suppression, accepted sensor history breaks at gap, last-sample reading and EOF once")
        } finally {
            route.stop()
            route.awaitClosed()
        }
    }
}

private enum class Transition { Retune, Disable, Stop }

private fun transition(signal: Signal, change: Transition, rate: Int = RATE) {
    Session(rate).use { session ->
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
            session.feed(signal.bytes)
            check(inFlight.await(2, TimeUnit.SECONDS))
            when (change) {
                Transition.Stop -> route.stop()
                Transition.Disable -> session.host.setEnabled(false)
                Transition.Retune -> {
                    session.host.invalidate("retune 1")
                    session.generation.set(1)
                    session.currentCenter.set(CENTER - 100_000)
                    session.host.invalidate("retune 2")
                    session.generation.set(2)
                    session.currentCenter.set(434_790_000)
                }
            }
            route.signalControl()
            release.countDown()
            if (change == Transition.Retune) {
                waitUntil("new route") { route.summary?.contains("active=true rate=$rate center=434790000") == true }
                val through = session.feed(signal.bytes)
                check(route.finish(PoolRoute.Fence(2, through)))
                session.assertComplete()
                check(session.readings().single().source.hardwareCenterHz == 434_790_000L)
                check(session.targets.sensors.value.single().observations == 1L)
            } else {
                if (change == Transition.Stop) route.awaitClosed()
                else waitUntil("disabled") { route.summary?.contains("active=false") == true }
                check(session.host.snapshot().reports.isEmpty() && session.targets.sensors.value.isEmpty())
            }
            check(session.errors.isEmpty()) { session.errors.toString() }
            println("PASS $change rejects copied old reading at host gate")
        } finally {
            release.countDown()
            route.stop()
            route.awaitClosed()
        }
    }
}

private fun overflow(vector: Vector, rate: Int = RATE) {
    val width = if (rate == NATIVE_RATE) 4 else 2
    val signal = synth(vector, rate)
    val prefix = ByteArray(rate / 5 * width) { if (width == 4) 0 else 128.toByte() }
    val cut = prefix.size / width + rate / 16
    val bytes = prefix + signal.bytes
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
            session.feed(bytes.copyOfRange(0, cut * width))
            check(entered.await(2, TimeUnit.SECONDS))
            release.countDown()
            waitUntil("overflow invalidated queue") {
                route.summary?.let { stat(it, "outputDrop") > 0 && stat(it, "staleBatches") > 0 } == true
            }
            // Finish the cut packet, then deliver one complete new packet.
            val tail = bytes.copyOfRange(cut * width, bytes.size) + signal.bytes
            val through = session.feed(tail, startIndex = cut.toLong())
            check(route.finish(PoolRoute.Fence(0, through)))
            session.assertComplete()
            val reading = session.readings().single()
            check(reading.observedSample > bytes.size / width && reading.reading.bits.hex == vector.hex)
            val summary = checkNotNull(route.summary)
            check(stat(summary, "outputDrop") > 0 && stat(summary, "poolSkip") == 0L)
            println("PASS overflow drops partial reading and recovers one new reading, producerDrops=0 peerSkips=0 $summary")
        } finally {
            release.countDown()
            route.stop()
            route.awaitClosed()
        }
    }
}

private fun optionalCaptures() {
    var available = 0
    val expected = File(fixtures, "expected.tsv").readLines().map { it.split('\t') }
    for (fields in expected + listOf(listOf("wh5-1024000.cu8"))) {
        val file = File(fixtures, fields[0])
        if (!file.isFile) {
            println("UNAVAILABLE capture ${file.name}")
            continue
        }
        ++available
        val rate = file.nameWithoutExtension.substringAfterLast('-').toInt()
        val reports = decode(file.name, file.readBytes(), rate, irregular).reports
        if (fields.size == 1) check(reports.isEmpty())
        else expectFields(reports.single().reading, fields.drop(1))
        println("PASS optional capture ${file.name}")
    }
    println("Capture coverage $available/8")
}

private fun legacyReading(bytes: ByteArray, rate: Int): IsmEvent.Reading {
    val clock = IqClock(SOURCE, "standalone", rate, CENTER, UTC)
    return IsmIqEngine().use { engine ->
        val output = mutableListOf<IsmEvent>()
        for (first in 0 until bytes.size / 2 step BLOCK) {
            val count = minOf(BLOCK, bytes.size / 2 - first)
            output += engine.process(bytes.copyOfRange(first * 2, (first + count) * 2), count, first.toLong(), clock)
        }
        output += engine.finish()
        output.filterIsInstance<IsmEvent.Reading>().single()
    }
}

private fun sameReading(a: IsmReading, b: IsmReading): Boolean =
    a.bits.bitCount == b.bits.bitCount && a.bits.copyBytes().contentEquals(b.bits.copyBytes()) &&
        a == b.copy(bits = a.bits)

private fun native2MHz(vectors: List<Vector>) {
    val chosen = vectors.filter { it.name in listOf("wh2", "wh2a", "nexus") }
    check(chosen.size == 3)
    for (vector in chosen) {
        val signal = synth(vector, NATIVE_RATE)
        val name = "native2m-" + vector.name
        val ordinary = decode(name, signal.bytes, NATIVE_RATE, startIndex = NATIVE_START)
        val rsp = decode("$name-rsp", signal.bytes, NATIVE_RATE, intArrayOf(4032), startIndex = NATIVE_START)
        val split = decode("$name-irregular", signal.bytes, NATIVE_RATE, irregular, startIndex = NATIVE_START)
        val reading = ordinary.reports.single()
        for (other in listOf(rsp.reports.single(), split.reports.single())) {
            check(sameReading(reading.reading, other.reading))
            check(reading == other.copy(reading = reading.reading))
        }
        check(stat(rsp.summary, "pulseEvents") == stat(ordinary.summary, "pulseEvents"))
        check(stat(split.summary, "pulseEvents") == stat(ordinary.summary, "pulseEvents"))
        expectFields(reading.reading, vector.fields)
        check(reading.reading.bits.hex == vector.hex && reading.reading.bits.bitCount == vector.bitCount)
        check(reading.reading.repetitions == vector.repeats)
        check(reading.reading.integrity == if (vector.ppm) IsmIntegrity.REPEATED_NO_CHECKSUM else IsmIntegrity.CRC8)
        val threshold = if (vector.ppm) 5500 else 1250
        val corrected = reading.signalSampleTwice / 2.0 - NATIVE_START
        val nominal = signal.lastFall + NATIVE_RATE.toLong() * threshold / 1_000_000
        check(abs(corrected - nominal) <= 80) { "$name corrected=$corrected nominal=$nominal" }
        println("PASS $name corrected signal delta=" + (corrected - nominal))
    }
    val wh2 = chosen.single { it.name == "wh2" }
    val signal = synth(wh2, NATIVE_RATE)
    val whole = decode("native2m-eof-reference", signal.bytes, NATIVE_RATE, startIndex = NATIVE_START).reports.single()
    val lastTick = (whole.observedSample - NATIVE_START).toInt()
    val eof = decode("native2m-eof-on-reading", signal.bytes.copyOf((lastTick + 1) * 4), NATIVE_RATE,
        intArrayOf(4032), startIndex = NATIVE_START).reports.single()
    check(whole == eof.copy(reading = whole.reading) && sameReading(whole.reading, eof.reading))
    val cut = NATIVE_RATE / 20
    val partialThenWhole = signal.bytes.copyOf(cut * 4) + signal.bytes
    val known = decode("native2m-known-gap", partialThenWhole, NATIVE_RATE, intArrayOf(4032), cut, startIndex = NATIVE_START)
    val unlocated = decode("native2m-unlocated-gap", partialThenWhole, NATIVE_RATE, intArrayOf(4032), cut,
        startIndex = NATIVE_START, unlocated = true)
    check(known.reports.single().let { a ->
        val b = unlocated.reports.single()
        sameReading(a.reading, b.reading) && a.observedSample == b.observedSample + 123 && a.signalSampleTwice == b.signalSampleTwice + 246
    })
    transition(signal, Transition.Retune, NATIVE_RATE)
    overflow(wh2, NATIVE_RATE)
}

fun main(args: Array<String>) {
    if (args.firstOrNull() == "--matrix") {
        val clock = args[1].toInt()
        val input = File(args[2])
        val vector = allVectors().first { it.name == "wh2" }
        if (args[3] == "generate") {
            val wave = synth(vector, clock)
            input.writeBytes(wave.bytes)
            return
        }
        val event =
            decode("matrix", input.readBytes(), clock, intArrayOf(args[3].toInt())).reports.single()
        expectFields(event.reading, vector.fields)
        println("FRAME ${event.reading.bits.hex} ${event.observedSample}")
        return
    }
    phoneClip(File(args.single()))
    val vectors = allVectors()
    verifyVectors(vectors)
    native2MHz(vectors)
    val wh2 = vectors.single { it.name == "wh2" }
    val nexus = vectors.single { it.name == "nexus" }
    negatives(wh2, nexus)
    historyAndEof(wh2)
    overflow(wh2)
    for (change in Transition.entries) transition(synth(wh2, RATE), change)
    optionalCaptures()
    println("PASS pooled ISM fixture and lifecycle suite")
}
