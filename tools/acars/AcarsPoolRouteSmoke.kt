package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqPacketHost
import dev.carpathian.sdr.core.decoders.acars.AcarsIqDecoder
import dev.carpathian.sdr.core.decoders.acars.AcarsIqFixtures
import dev.carpathian.sdr.core.decoders.acars.AcarsIqReport
import dev.carpathian.sdr.core.decoders.acars.AviationPresets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.locks.LockSupport

/** Host-only check of the production Kotlin route, JNI, shared pool and modem. */
fun main() {
    for (preset in listOf(AviationPresets.EUROPE_ACARS, AviationPresets.NORTH_AMERICA_ACARS)) {
        val plan = preset.acarsPlan()
        val iq = AcarsIqFixtures.generate(plan)
        val expected = AcarsIqFixtures.decode(plan, iq)
        val rate = plan.preferredRate
        val center = plan.centerHz
        val source = "receiver-smoke"
        val host = IqPacketHost(AcarsIqDecoder(plan))
        host.setEnabled(true)
        host.beginSource(source)
        val ticket = host.ticket()
        val errors = ConcurrentLinkedQueue<String>()
        val stream =
            Wp1Native.open(
                rate,
                16384,
                center,
                2, // AM
                (plan.channelsHz.first() - center).toInt(),
                10000,
                false,
                -120f,
            )
        val route =
            AcarsPoolRoute(
                source,
                null,
                AcarsPoolRoute.native(stream),
                selection = {
                    if (host.wants(source, ticket)) AcarsPoolRoute.Selection(plan, ticket) else null
                },
                currentInput = { generation, frequency -> generation == 0 && frequency == center },
                publish = { revision, output, current ->
                    host.publishExternal(source, revision, output, current)
                },
                onError = { errors.add(it) },
            )
        try {
            route.start()
            check(route.awaitReady())
            var first = 0
            while (first < iq.size / 2) {
                val count = minOf(16384, iq.size / 2 - first)
                val bytes = iq.copyOfRange(first * 2, (first + count) * 2)
                check(Wp1Native.push(stream, bytes, count, false, first.toLong(), center, 0, false))
                first += count
                LockSupport.parkNanos(count * 1_000_000_000L / rate)
            }
            route.finish(PoolRoute.Fence(0, first.toLong()))
            check(errors.isEmpty()) { errors.toString() }
            val state = host.snapshot()
            check(state.status == "Complete") { state.status }
            check(state.reports.size == expected.size)
            val reports = state.reports.map { it as AcarsIqReport }
            val key: (AcarsIqReport) -> Pair<Long, Long> = { it.channelHz to it.observedSample }
            val byPosition = expected.associateBy(key)
            for (report in reports) {
                val reference = byPosition.getValue(key(report))
                check(report.block.rawBytes.contentEquals(reference.block.rawBytes))
                check(report.signalSampleTwice == reference.signalSampleTwice)
            }
            val summary = checkNotNull(route.summary)
            check(summary.contains("outputDrop=0 ") && summary.contains("poolSkip=0 ")) { summary }
            check(summary.endsWith("validatedFrames=${expected.size}")) { summary }
            val finalDiagnostics = checkNotNull(route.diagnostics.value)
            check(!finalDiagnostics.active && finalDiagnostics.sourceId == source)
            println("PASS ${plan.id}: ${reports.size} exact reports through production JNI and EOF")
            println(summary)
        } finally {
            route.stop()
            route.awaitClosed()
            Wp1Native.close(stream)
        }
    }
}
