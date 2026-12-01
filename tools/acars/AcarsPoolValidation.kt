import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.PacketOutput
import dev.carpathian.sdr.core.decoders.acars.*
import java.io.File
import kotlin.math.*
import kotlin.random.Random

internal object Wp2Host {
    init {
        System.loadLibrary("acars_pool_host")
    }

    external fun open(frequencies: LongArray): Long

    external fun pushRead(
        handle: Long,
        iq: ByteArray,
        count: Int,
        first: Long,
        rate: Int,
        center: Long,
        generation: Int,
        boundary: Boolean,
        signed: Boolean,
        pcm: Array<FloatArray>,
        counts: IntArray,
        timing: LongArray,
    ): Boolean

    external fun close(handle: Long)

    external fun openCompat(): Long

    external fun closeCompat(handle: Long)

    external fun convert(
        handle: Long,
        input: ByteArray,
        count: Int,
        first: Long,
        output: ByteArray,
        outFirst: LongArray,
    ): Int
}

private class PoolDecoder(private val plan: AcarsChannelPlan) : AutoCloseable {
    private val handle = Wp2Host.open(plan.channelsHz.toLongArray())
    private val engine = AcarsIqEngine(plan)
    private val batch =
        AcarsPcmBatch(
            Array(plan.channelsHz.size) { FloatArray(1024) },
            IntArray(plan.channelsHz.size),
        )
    private val timing = LongArray(4)

    fun push(
        iq: ByteArray,
        count: Int,
        first: Long,
        clock: IqClock,
        generation: Int = 1,
        boundary: Boolean = false,
        signed: Boolean = false,
    ): List<PacketOutput> {
        if (
            !Wp2Host.pushRead(
                handle,
                iq,
                count,
                first,
                clock.sampleRate,
                clock.hardwareCenterHz,
                generation,
                boundary,
                signed,
                batch.channels,
                batch.counts,
                timing,
            )
        )
            return emptyList()
        return engine.processPoolPcm(batch, timing[2], timing[1], clock, timing[0], timing[3])
    }

    fun finish() = engine.finish()

    override fun close() {
        engine.close()
        Wp2Host.close(handle)
    }
}

private fun parity(oracle: File) {
    val expected = oracle.readLines().groupBy { it.split('\t').take(2) }
    for (preset in wp2Plans) {
        val plan = preset.acarsPlan()
        val iq = AcarsIqFixtures.generate(plan)
        val retuned by lazy { AcarsIqFixtures.generate(plan, center = plan.centerHz + 5000) }
        for (scenario in wp2Scenarios) PoolDecoder(plan).use { decoder ->
            val reports =
                wp2Inputs(plan, scenario, iq) { retuned }
                    .flatMap { b ->
                        wp2Reports(
                            decoder.push(
                                b.iq,
                                b.count,
                                b.first,
                                b.clock,
                                b.generation,
                                b.discontinuity,
                            )
                        )
                    }
                    .toList() + wp2Reports(decoder.finish())
            val actual = reports.sorted().map { "${plan.id}\t$scenario\t$it" }
            val golden = checkNotNull(expected[listOf(plan.id, scenario)])
            check(actual == golden) {
                "${plan.id}/$scenario exact parity: missing=${golden - actual.toSet()} extra=${actual - golden.toSet()}"
            }
            println("PASS ${plan.id}/$scenario ${actual.size} exact frames including clocks")
        }
    }
}

private fun nativePrecision() {
    for (preset in wp2Plans) {
        val plan = preset.acarsPlan()
        val reference =
            AcarsIqFixtures.decode(plan, AcarsIqFixtures.generate(plan)).associateBy {
                it.channelHz to AcarsIqFixtures.payload(it)
            }
        for (rate in listOf(plan.preferredRate, 2_000_000)) {
            val input = AcarsIqFixtures.generate(plan, rate, signed = true)
            val clock = IqClock("synthetic-cs16", "precision", rate, plan.centerHz)
            val frames = mutableListOf<PacketOutput>()
            PoolDecoder(plan).use { decoder ->
                var at = 0
                var i = 0
                val chunks = intArrayOf(16384, 257, 8191, 3)
                while (at < input.size / 4) {
                    val count = minOf(chunks[i++ % chunks.size], input.size / 4 - at)
                    frames +=
                        decoder.push(
                            input.copyOfRange(at * 4, (at + count) * 4),
                            count,
                            at.toLong(),
                            clock,
                            signed = true,
                        )
                    at += count
                }
                frames += decoder.finish()
            }
            val reports =
                frames.filterIsInstance<PacketOutput.Data>().map { it.report as AcarsIqReport }
            val unique = reports.associateBy { it.channelHz to AcarsIqFixtures.payload(it) }
            check(reports.size == reference.size && unique.keys == reference.keys)
            var maxDifference = 0.0
            for ((key, r) in unique) {
                val legacy = reference.getValue(key)
                check(r.block.rawBytes.contentEquals(legacy.block.rawBytes))
                val nativeTime = r.signalSampleTwice.toDouble() / (2 * rate)
                val legacyTime = legacy.signalSampleTwice.toDouble() / (2 * plan.preferredRate)
                maxDifference = max(maxDifference, abs(nativeTime - legacyTime) * 1e6)
            }
            check(maxDifference <= 125.0) {
                "Unexpected corrected time difference $maxDifference µs"
            }
            println(
                "PASS ${plan.id} synthetic CS16 $rate: ${reports.size} exact frames, max corrected delta $maxDifference µs"
            )
        }
    }
}

private val sweepPlan = AcarsChannelPlan("sweep", listOf(131_525_000), 131_625_000, 1_024_000)
private const val packetCount = 100
private val sweepWire = run {
    val bytes =
        "2.N123AB\u0015H11\u0002S01ATEST01WP2\u0003"
            .map { (it.code or if (Integer.bitCount(it.code) % 2 == 0) 128 else 0).toByte() }
            .toByteArray()
    val crc = AcarsBlock.crc(bytes)
    byteArrayOf(1) + bytes + byteArrayOf(crc.toByte(), (crc ushr 8).toByte(), 0x7f)
}
private val tones = run {
    val preamble = ByteArray(20) { 0xff.toByte() } + byteArrayOf(0xab.toByte(), 0x2a, 0x16, 0x16)
    var previous = 1
    (preamble + sweepWire)
        .flatMap { byte ->
            (0..7).map { k ->
                val bit = (byte.toInt() ushr k) and 1
                val high = bit == previous
                previous = bit
                high
            }
        }
        .toBooleanArray()
}
private val tonePhase =
    DoubleArray(tones.size + 1).also { phase ->
        for (k in tones.indices) phase[k + 1] = phase[k] + if (tones[k]) 2 * PI else PI
    }

// Same continuous carrier/MSK equations for both clocks. A and B share each
// exact quantized CS16 block. C samples the same equations on the legacy clock.
private class SweepWave(private val rate: Int, level: Int, noiseDbfs: Int = -100) {
    private val wanted = 10.0.pow(level / 20.0)
    private val neighbor = 10.0.pow(-3 / 20.0)
    private val noise = sqrt(1.5) * 10.0.pow(noiseDbfs / 20.0)
    private val random = Random(0x41434152)
    private val wantedStep = -2 * PI * 100000 / rate
    private val neighborStep = 2 * PI * 300000 / rate
    private val wantedCos = cos(wantedStep)
    private val wantedSin = sin(wantedStep)
    private val neighborCos = cos(neighborStep)
    private val neighborSin = sin(neighborStep)
    private val wantedPhase = DoubleArray(packetCount) { Random(55579 + it).nextDouble(2 * PI) }
    private val neighborPhase = DoubleArray(packetCount) { Random(10133 + it).nextDouble(2 * PI) }
    private val period = (rate * 0.24).roundToInt()
    val total = period * packetCount
    var clipped = 0
        private set

    private var packet = -1
    private var wr = 0.0
    private var wi = 0.0
    private var nr = 0.0
    private var ni = 0.0

    fun fill(buffer: ByteArray, first: Int, count: Int, signed: Boolean, step: Int = 1) {
        for (n in 0 until count) {
            val at = first + n
            val p = at / period
            if (p != packet) {
                packet = p
                wr = cos(wantedPhase[p])
                wi = sin(wantedPhase[p])
                nr = cos(neighborPhase[p])
                ni = sin(neighborPhase[p])
            }
            val t = ((at % period).toDouble() / rate - 0.03) * 2400
            val bit = floor(t).toInt()
            val am =
                if (bit in tones.indices) {
                    0.8 * sin(tonePhase[bit] + (t - bit) * if (tones[bit]) 2 * PI else PI)
                } else 0.0
            val envelope = wanted * (1 + am)
            val x = envelope * wr + neighbor * nr + noise * (2 * random.nextDouble() - 1)
            val y = envelope * wi + neighbor * ni + noise * (2 * random.nextDouble() - 1)
            if (abs(x) >= 1 || abs(y) >= 1) clipped++
            if (signed) {
                val i = (32768 * x / step).roundToInt().coerceIn(-32768 / step, 32767 / step) * step
                val q = (32768 * y / step).roundToInt().coerceIn(-32768 / step, 32767 / step) * step
                buffer[4 * n] = i.toByte()
                buffer[4 * n + 1] = (i shr 8).toByte()
                buffer[4 * n + 2] = q.toByte()
                buffer[4 * n + 3] = (q shr 8).toByte()
            } else {
                buffer[2 * n] = (127.5 * x + 127.5).roundToInt().coerceIn(0, 255).toByte()
                buffer[2 * n + 1] = (127.5 * y + 127.5).roundToInt().coerceIn(0, 255).toByte()
            }
            val r = wr * wantedCos - wi * wantedSin
            wi = wi * wantedCos + wr * wantedSin
            wr = r
            val v = nr * neighborCos - ni * neighborSin
            ni = ni * neighborCos + nr * neighborSin
            nr = v
        }
    }

    fun packetIndex(observed: Long) = (observed / period).toInt()
}

private fun sweep(level: Int, compat: Boolean) {
    val plan = sweepPlan
    val nativeRate = 2_000_000
    val nativeClock = IqClock("synthetic-cs16", "sweep", nativeRate, plan.centerHz)
    val convertedClock =
        IqClock("pinned-host-conversion", "sweep", plan.preferredRate, plan.centerHz)
    val rtlClock = IqClock("synthetic-cu8", "sweep", plan.preferredRate, plan.centerHz)
    val nativeWave = SweepWave(nativeRate, level)
    val a14Wave = SweepWave(nativeRate, level, noiseDbfs = -80)
    val rtlWave = SweepWave(plan.preferredRate, level)
    val recovered = Array(4) { BooleanArray(packetCount) }
    val unexpected = IntArray(4)
    fun count(path: Int, events: List<PacketOutput>) {
        for (event in events) if (event is PacketOutput.Data) {
            val r = event.report as AcarsIqReport
            val index =
                when (path) {
                    0,
                    3 -> nativeWave.packetIndex(r.observedSample)
                    1 -> nativeWave.packetIndex(r.observedSample * 125 / 64 - 48)
                    else -> rtlWave.packetIndex(r.observedSample)
                }
            if (
                r.channelHz != plan.channelsHz[0] ||
                    !r.block.rawBytes.contentEquals(sweepWire) ||
                    index !in 0 until packetCount ||
                    recovered[path][index]
            )
                unexpected[path]++
            else recovered[path][index] = true
        }
    }

    val adapter = if (compat) Wp2Host.openCompat() else 0L
    try {
        PoolDecoder(plan).use { pool ->
            AcarsIqEngine(plan, ::NativeAcarsFrontend).use { converted ->
                val signed = ByteArray(65536)
                val cu8 = ByteArray(32768)
                val outputFirst = LongArray(1)
                var first = 0
                while (first < nativeWave.total) {
                    val size = minOf(16384, nativeWave.total - first)
                    nativeWave.fill(signed, first, size, true)
                    count(0, pool.push(signed, size, first.toLong(), nativeClock, signed = true))
                    if (compat) {
                        val samples =
                            Wp2Host.convert(adapter, signed, size, first.toLong(), cu8, outputFirst)
                        if (samples != 0)
                            count(
                                1,
                                converted.process(cu8, samples, outputFirst[0], convertedClock),
                            )
                    }
                    first += size
                }
                count(0, pool.finish())
                if (compat) count(1, converted.finish())
            }
        }
    } finally {
        if (compat) Wp2Host.closeCompat(adapter)
    }
    AcarsIqEngine(plan, ::NativeAcarsFrontend).use { rtl ->
        val iq = ByteArray(32768)
        var first = 0
        while (first < rtlWave.total) {
            val size = minOf(16384, rtlWave.total - first)
            rtlWave.fill(iq, first, size, false)
            count(2, rtl.process(iq, size, first.toLong(), rtlClock))
            first += size
        }
        count(2, rtl.finish())
    }
    PoolDecoder(plan).use { pool ->
        val iq = ByteArray(65536)
        var first = 0
        while (first < a14Wave.total) {
            val size = minOf(16384, a14Wave.total - first)
            a14Wave.fill(iq, first, size, signed = true, step = 4)
            count(3, pool.push(iq, size, first.toLong(), nativeClock, signed = true))
            first += size
        }
        count(3, pool.finish())
    }
    check(nativeWave.clipped == 0 && rtlWave.clipped == 0 && a14Wave.clipped == 0)
    check(unexpected.all { it == 0 }) {
        "Unexpected frames at $level: ${unexpected.contentToString()}"
    }
    println(
        listOf(
                level,
                recovered[0].count { it },
                if (compat) recovered[1].count { it } else "NA",
                recovered[2].count { it },
                recovered[3].count { it },
            )
            .joinToString(",")
    )
}

fun main(args: Array<String>) {
    when (args[0]) {
        "parity" -> {
            parity(File(args[1]))
            nativePrecision()
        }
        "sweep" -> sweep(args[1].toInt(), args.getOrNull(2) == "--compat")
        else -> error("Expected parity or sweep")
    }
}
