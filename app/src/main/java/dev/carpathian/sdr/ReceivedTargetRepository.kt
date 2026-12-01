package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shared by PCM and IQ coordinators. At most 512 retained raw report identities for deduplication;
 * target state has its own independent bounded lifetime.
 */
class ReceivedTargetRepository {
    private val sensorState =
        MutableStateFlow<List<dev.carpathian.sdr.core.decoders.ism.IsmSensor>>(emptyList())
    val sensors = sensorState.asStateFlow()
    private val resolved = linkedMapOf<PacketReport, PacketReport>()

    @Synchronized fun enriched(r: PacketReport) = resolved[r] ?: r

    private val reducer = ReceivedTargetReducer()
    private val consumed = mutableMapOf<String, Set<PacketReport>>()
    private val mutable = MutableStateFlow<List<ReceivedTarget>>(emptyList())
    val state = mutable.asStateFlow()

    @Synchronized
    fun event(protocol: String, event: PacketOutput) {
        when (event) {
            is PacketOutput.Data -> {
                reducer.accept(event.report)
                val report = event.report
                if (report is dev.carpathian.sdr.core.decoders.adsb.AdsbPacketReport) {
                    val position =
                        reducer.aircraft(report.event.decoded.icao)?.position?.takeIf {
                            it.sample == report.observedSample && it.source == report.source
                        }
                    resolved[report] = report.copy(resolvedPosition = position)
                    while (resolved.size > 256) resolved.remove(resolved.keys.first())
                }
            }
            is PacketOutput.Gap -> reducer.gap(protocol)
            else -> Unit
        }
    }

    @Synchronized
    fun publish() {
        mutable.value = reducer.snapshot()
        sensorState.value = reducer.sensors()
    }

    @Synchronized
    fun sync(protocol: String, reports: List<PacketReport>) {
        val previous = consumed[protocol].orEmpty()
        val new = reports.filter { it !in previous }
        consumed[protocol] = reports.toSet()
        if (new.isNotEmpty()) {
            new.forEach(reducer::accept)
            mutable.value = reducer.snapshot()
            sensorState.value = reducer.sensors()
        }
    }

    @Synchronized
    fun clear(protocol: String) {
        consumed.remove(protocol)
        if (protocol == "adsb") resolved.clear()
        reducer.clear(protocol)
        mutable.value = reducer.snapshot()
        sensorState.value = reducer.sensors()
    }
}
