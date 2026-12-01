import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.PacketOutput
import dev.carpathian.sdr.core.decoders.acars.*

internal data class Wp2Input(
    val iq: ByteArray,
    val count: Int,
    val first: Long,
    val clock: IqClock,
    val generation: Int,
    val discontinuity: Boolean,
)

internal val wp2Plans = listOf(AviationPresets.EUROPE_ACARS, AviationPresets.NORTH_AMERICA_ACARS)
internal val wp2Scenarios = listOf("regular", "fragmented", "explicit", "gap", "retune", "restart")

internal fun wp2Inputs(
    plan: AcarsChannelPlan,
    scenario: String,
    original: ByteArray,
    retuned: () -> ByteArray,
): Sequence<Wp2Input> = sequence {
    val origin = (1L shl 40) + 3
    val source = IqClock("synthetic", "one", plan.preferredRate, plan.centerHz, 1_700_000_000_000)
    val sizes = if (scenario == "regular") intArrayOf(16384) else intArrayOf(16384, 257, 8191, 3)
    val last = original.size / 2
    val mid = last / 2 + 7
    var step = 0
    suspend fun SequenceScope<Wp2Input>.part(
        iq: ByteArray,
        begin: Int,
        end: Int,
        index: Long,
        clock: IqClock,
        generation: Int = 1,
        boundary: Boolean = false,
    ) {
        var at = begin
        while (at < end) {
            val count = minOf(sizes[step++ % sizes.size], end - at)
            yield(
                Wp2Input(
                    iq.copyOfRange(at * 2, (at + count) * 2),
                    count,
                    index + at - begin,
                    clock,
                    generation,
                    boundary && at == begin,
                )
            )
            at += count
        }
    }
    when (scenario) {
        "regular",
        "fragmented" -> part(original, 0, last, origin, source)
        "explicit",
        "gap" -> {
            part(original, 0, mid, origin, source)
            val explicit = scenario == "explicit"
            val clock = if (explicit) source.copy(segmentId = "explicit") else source
            part(
                original,
                mid,
                last,
                origin + mid + if (explicit) 0 else 12345,
                clock,
                boundary = explicit,
            )
        }
        "retune" -> {
            part(original, 0, mid, origin, source)
            part(
                retuned(),
                0,
                last,
                origin + mid,
                source.copy(
                    segmentId = "retune",
                    hardwareCenterHz = source.hardwareCenterHz + 5000,
                ),
                2,
            )
        }
        "restart" -> {
            part(original, 0, mid, origin, source)
            part(original, 0, last, 0, source.copy(sourceId = "replacement", segmentId = "two"), 2)
        }
        else -> error("Unknown test scenario")
    }
}

internal fun wp2Reports(events: List<PacketOutput>): List<String> =
    events.filterIsInstance<PacketOutput.Data>().map { event ->
        val r = event.report as AcarsIqReport
        val wire = r.block.rawBytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        listOf(
                r.source.sourceId,
                r.source.segmentId,
                r.source.sampleRate,
                r.source.hardwareCenterHz,
                r.channelHz,
                r.observedSample,
                r.signalSampleTwice,
                r.receptionUtcMillis,
                wire,
            )
            .joinToString("\t")
    }

fun main() {
    for (preset in wp2Plans) {
        val plan = preset.acarsPlan()
        val iq = AcarsIqFixtures.generate(plan)
        val retuned by lazy { AcarsIqFixtures.generate(plan, center = plan.centerHz + 5000) }
        for (scenario in wp2Scenarios) {
            AcarsIqEngine(plan, ::NativeAcarsFrontend).use { engine ->
                val frames =
                    wp2Inputs(plan, scenario, iq) { retuned }
                        .flatMap { b ->
                            wp2Reports(engine.process(b.iq, b.count, b.first, b.clock))
                        }
                        .toList() + wp2Reports(engine.finish())
                check(frames.isNotEmpty())
                for (f in frames.sorted()) println("${plan.id}\t$scenario\t$f")
            }
        }
    }
}
