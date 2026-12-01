package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.acars.*
import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs

internal object Acars5120Probe {
    external fun snapshot(handle: Long, values: LongArray)
}

private const val RATE = 5_120_000
private const val ORIGIN = (1L shl 40) + 73
private val cpu = ManagementFactory.getThreadMXBean()
private fun stat(summary: String, name: String) =
    Regex("(?:^| )$name=(-?[0-9]+)(?: |$)").find(summary)!!.groupValues[1].toLong()

private fun waitUntil(label: String, condition: () -> Boolean) {
    val end = System.nanoTime() + 5_000_000_000
    while (!condition()) {
        check(System.nanoTime() < end) { label }
        Thread.sleep(1)
    }
}

private class Session(
    val plan: AcarsChannelPlan,
    val rate: Int,
    block: Int,
    captureCenter: Long = plan.centerHz,
    val beforePublish: (List<PacketOutput>) -> Unit = {},
) : AutoCloseable {
    val errors = ConcurrentLinkedQueue<String>()
    val accepted = ConcurrentLinkedQueue<PacketOutput>()
    val host = IqPacketHost(AcarsIqDecoder(plan)) { _, output -> accepted.add(output) }
    val generation = AtomicInteger()
    val center = AtomicLong(captureCenter)
    val handle = Wp1Native.open(rate, block, captureCenter, 2,
        (plan.channelsHz.first() - captureCenter).toInt(), 10000, false, -120f)
    private val native = AcarsPoolRoute.native(handle)
    val worker = LongArray(6) { -1 }
    var readerCpu = 0L
    private var readerStart = 0L
    private val port = object : AcarsPoolRoute.Port by native {
        override fun attach(plan: AcarsChannelPlan): Long {
            readerStart = cpu.currentThreadCpuTime
            return native.attach(plan)
        }
        override fun detach(handle: Long): Boolean {
            Acars5120Probe.snapshot(handle, worker)
            readerCpu = cpu.currentThreadCpuTime - readerStart
            return native.detach(handle)
        }
    }
    val route = AcarsPoolRoute(
        "acars-wide-host", 1_700_000_000_000, port,
        selection = {
            val ticket = host.ticket()
            if (host.wants("acars-wide-host", ticket)) AcarsPoolRoute.Selection(plan, ticket) else null
        },
        currentInput = { gen, hz -> gen == generation.get() && hz == center.get() },
        publish = { ticket, events, current ->
            beforePublish(events)
            host.publishExternal("acars-wide-host", ticket, events, current)
        },
        onError = { errors.add(it) },
    )

    init {
        host.beginSource("acars-wide-host")
        host.setEnabled(true)
        route.start()
        check(route.awaitReady())
    }

    fun feed(
        input: ByteArray, widths: IntArray, origin: Long = ORIGIN,
        cut: Int? = null, unlocated: Boolean = false, until: () -> Boolean = { false },
    ): Long {
        val total = input.size / 4
        var at = 0
        var block = 0
        while (at < total && !until()) {
            val limit = if (cut != null && at < cut) cut else total
            val count = minOf(widths[block++ % widths.size], limit - at)
            val first = origin + at + if (cut != null && !unlocated && at >= cut) 123 else 0
            check(Wp1Native.push(handle, input.copyOfRange(at * 4, (at + count) * 4),
                count, true, first, center.get(), generation.get(), unlocated && at == cut))
            at += count
            LockSupport.parkNanos(maxOf(100_000L, count * 1_000_000_000L / rate))
        }
        return origin + at + if (cut != null && !unlocated && at > cut) 123 else 0
    }

    fun reports() = accepted.filterIsInstance<PacketOutput.Data>().map { it.report as AcarsIqReport }

    fun finish(through: Long) {
        check(route.finish(PoolRoute.Fence(generation.get(), through))) { "${errors} ${route.summary}" }
        check(errors.isEmpty()) { errors.toString() }
        check(accepted.count { it == PacketOutput.End } == 1 && accepted.last() == PacketOutput.End)
        check(host.snapshot().status == "Complete")
    }

    fun summary() = checkNotNull(route.summary)

    override fun close() {
        route.stop()
        route.awaitClosed()
        Wp1Native.close(handle)
    }
}

private fun key(report: AcarsIqReport) = report.channelHz to AcarsIqFixtures.payload(report)
private fun fingerprint(report: AcarsIqReport) =
    listOf(report.channelHz, report.observedSample, report.signalSampleTwice,
        report.receptionUtcMillis, report.block.rawBytes.toList())

private fun replay(
    plan: AcarsChannelPlan, bytes: ByteArray, widths: IntArray, rate: Int = RATE,
    cut: Int? = null, unlocated: Boolean = false, origin: Long = ORIGIN,
    captureCenter: Long = plan.centerHz,
): List<AcarsIqReport> = Session(plan, rate, widths.max(), captureCenter).use { session ->
    val through = session.feed(bytes, widths, origin, cut, unlocated)
    session.finish(through)
    val reports = session.reports()
    check(reports.all { it.source.sampleRate == rate && it.source.hardwareCenterHz == captureCenter })
    val summary = session.summary()
    for (counter in listOf("rejectedInput", "poolSkip", "outputDrop", "staleBatches", "staleReports"))
        check(stat(summary, counter) == 0L) { summary }
    check(stat(summary, "unlocated") == if (unlocated) 1L else 0L)
    check(stat(summary, "gaps") == if (cut == null) 0L else 1L)
    if (cut == null && rate == RATE) {
        check(stat(summary, "pcm/ch") == bytes.size / 4L / 80) { summary }
        check(reports.all { (it.observedSample - origin) % 80 == 79L })
        check(reports.all { it.signalSampleTwice == 2 * it.observedSample - 5237 })
    }
    val seconds = bytes.size / 4.0 / rate
    val ratio = (session.worker[0] + session.readerCpu) / 1e9 / seconds
    check(session.worker[0] >= 0 && session.worker[4] == 0L)
    check(session.worker[5] == if (cut != null && !unlocated) 123L else 0L)
    val producer = LongArray(16)
    check(Wp1Native.snapshot(session.handle, producer))
    check(producer[3] == 0L && producer[4] == 0L)
    println("PASS ${plan.id} rate=$rate widths=${widths.contentToString()} origin=$origin cut=$cut " +
        "unlocated=$unlocated frames=${reports.size} cpu/input=$ratio inputQueueHighWater=${session.worker[2]} " +
        "knownMissing=${session.worker[5]} producerDrops=${producer[3]} $summary")
    reports
}

private fun transitions(plan: AcarsChannelPlan, bytes: ByteArray) {
    for (retune in listOf(false, true)) {
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        Session(plan, RATE, 4032) { events ->
            if (blocked.count != 0L && events.any { it is PacketOutput.Data }) {
                blocked.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }.use { session ->
            try {
                val through = session.feed(bytes, intArrayOf(4032), until = { blocked.count == 0L })
                check(blocked.await(2, TimeUnit.SECONDS))
                session.host.invalidate(if (retune) "Retune" else "Stop")
                if (retune) {
                    session.center.set(plan.centerHz + 5000)
                    session.generation.set(1)
                    session.route.signalControl()
                } else session.route.stop()
                release.countDown()
                if (retune) {
                    waitUntil("new generation attachment") {
                        session.route.diagnostics.value?.let { it.active && it.ticket == session.host.ticket() } == true
                    }
                    val shifted = AcarsIqFixtures.generate(plan, RATE, center = plan.centerHz + 5000, signed = true)
                    val end = session.feed(shifted, intArrayOf(4032), origin = through)
                    session.finish(end)
                    val expected = plan.channelsHz.indices.sumOf { AcarsIqFixtures.expected(it % 4).size }
                    check(session.reports().size == expected)
                    check(session.reports().all {
                        it.source.hardwareCenterHz == plan.centerHz + 5000 && it.observedSample >= through
                    })
                } else {
                    session.route.awaitClosed()
                    check(session.reports().isEmpty())
                }
                check(session.errors.isEmpty())
                check(stat(session.summary(), "staleReports") > 0)
                println("PASS ${if (retune) "retune" else "stop"} rejected copied old reports $through")
            } finally { release.countDown() }
        }
    }
}

private fun overflow(plan: AcarsChannelPlan, bytes: ByteArray) {
    val blocked = CountDownLatch(1)
    val release = CountDownLatch(1)
    Session(plan, RATE, 4032) {
        if (blocked.count != 0L) {
            blocked.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
    }.use { session ->
        try {
            val prefix = bytes.copyOf(RATE / 2 * 4)
            val through = session.feed(prefix, intArrayOf(4032))
            check(blocked.await(2, TimeUnit.SECONDS))
            release.countDown()
            waitUntil("bounded output overflow") {
                session.route.summary?.let { stat(it, "outputDrop") > 0 && stat(it, "staleBatches") > 0 } == true
            }
            val end = session.feed(bytes, intArrayOf(4032), origin = through)
            session.finish(end)
            val expected = plan.channelsHz.indices.sumOf { AcarsIqFixtures.expected(it % 4).size }
            check(session.reports().size == expected && session.reports().all { it.observedSample > through })
            check(stat(session.summary(), "outputDrop") > 0 && stat(session.summary(), "poolSkip") == 0L)
            println("PASS bounded overflow reset and recovered $expected frames ${session.summary()}")
        } finally { release.countDown() }
    }
}

fun main(args: Array<String>) {
    for (preset in listOf(AviationPresets.EUROPE_ACARS, AviationPresets.NORTH_AMERICA_ACARS)) {
        val plan = preset.acarsPlan()
        val bytes = AcarsIqFixtures.generate(plan, RATE, signed = true)
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        println("FIXTURE ${plan.id} format=CS16_LE rate=$RATE complex=${bytes.size / 4} sha256=$sha")
        val legacy = AcarsIqFixtures.decode(plan, AcarsIqFixtures.generate(plan))
        val expected = legacy.associateBy(::key)
        val regular = replay(plan, bytes, intArrayOf(16384))
        check(regular.size == expected.size && regular.map(::key).toSet() == expected.keys)
        for (report in regular) check(report.block.rawBytes.contentEquals(expected.getValue(key(report)).block.rawBytes))
        val maxDelta = regular.maxOf {
            abs((it.signalSampleTwice - 2 * ORIGIN) / (2.0 * RATE) -
                expected.getValue(key(it)).signalSampleTwice / (2.0 * plan.preferredRate))
        }
        check(maxDelta <= .000125) { "Source-clock delta $maxDelta" }
        println("PASS ${plan.id} exact payloads/BCS on every channel maxClockDeltaUs=${maxDelta * 1e6}")
        for (report in regular) println("REPORT channel=${report.channelHz} observed=${report.observedSample} " +
            "signalTwice=${report.signalSampleTwice} rawWithBcs=" +
            report.block.rawBytes.joinToString("") { "%02x".format(it.toInt() and 255) })
        for (widths in listOf(intArrayOf(4032), intArrayOf(1, 3, 257, 16384, 8191, 31)))
            check(replay(plan, bytes, widths).map(::fingerprint) == regular.map(::fingerprint))
        val last = (regular.maxOf { it.observedSample } - ORIGIN).toInt()
        check(replay(plan, bytes.copyOf((last + RATE / 100) * 4), intArrayOf(4032)).map(::fingerprint) == regular.map(::fingerprint))
        // Break the capture during its first message. Compare explicit missing time
        // with an unknown gap at the same cut, using independently reset epochs.
        val firstFrame = regular.minBy { it.observedSample }
        val cut = (firstFrame.observedSample - ORIGIN -
            firstFrame.block.rawBytes.size * 8L * RATE / 2400 / 2).toInt()
        val known = replay(plan, bytes, intArrayOf(4032), cut = cut)
        val unknown = replay(plan, bytes, intArrayOf(4032), cut = cut, unlocated = true)
        check(known.size < regular.size && known.isNotEmpty() && known.size == unknown.size)
        check(known.zip(unknown).all { (a, b) ->
            key(a) == key(b) && a.observedSample == b.observedSample + 123 &&
                a.signalSampleTwice == b.signalSampleTwice + 246
        })
        if (plan.channelsHz.size == 4) {
            // Last channel is exactly 32 kHz inside the advertised 5 MHz filter.
            val center = plan.channelsHz.max() - 2_468_000
            val edge = AcarsIqFixtures.generate(plan, RATE, center = center, signed = true)
            val reports = replay(plan, edge, intArrayOf(4032), captureCenter = center)
            check(reports.size == expected.size && reports.map(::key).toSet() == expected.keys)
            for (report in reports)
                check(report.block.rawBytes.contentEquals(expected.getValue(key(report)).block.rawBytes))
            println("PASS all Europe channels at usable-filter edge, maximum offset 2468000 Hz")
        }
        val native2m = replay(plan, AcarsIqFixtures.generate(plan, 2_000_000, signed = true),
            intArrayOf(4032), rate = 2_000_000)
        check(native2m.map(::key).toSet() == expected.keys && native2m.size == expected.size)
        if (plan.channelsHz.size == 5) {
            transitions(plan, bytes)
            overflow(plan, bytes)
        }
    }
    for ((name, preset) in listOf("eu" to AviationPresets.EUROPE_ACARS, "na" to AviationPresets.NORTH_AMERICA_ACARS)) {
        val directory = java.io.File(args.single())
        val plan = preset.acarsPlan()
        val input = java.io.File(directory, "distinct-$name.cs16").readBytes()
        val expected = java.io.File(directory, "distinct-$name.tsv").readLines().map { line ->
            val fields = line.split('	')
            fields[0].toLong() to fields[1]
        }.toSet()
        val regular = replay(plan, input, intArrayOf(16384))
        val rsp = replay(plan, input, intArrayOf(4032))
        check(regular.size == expected.size && regular.map(::key).toSet() == expected)
        check(rsp.map(::fingerprint) == regular.map(::fingerprint))
        check(regular.map { AcarsIqFixtures.payload(it) }.distinct().size == expected.size)
        println("PASS distinct oracle payload on every $name channel, exact RSP block positions")
    }

}
