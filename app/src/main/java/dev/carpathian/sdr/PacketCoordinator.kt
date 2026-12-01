package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.PacketHost
import dev.carpathian.sdr.core.decoders.aprs.AprsPacketDecoder
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Process/service lifetime, independent of Activity and map visibility. */
class PacketCoordinator(
    val targets: ReceivedTargetRepository = ReceivedTargetRepository(),
    decoder: dev.carpathian.sdr.core.decoders.PacketDecoder = AprsPacketDecoder(),
    private val protocol: String = "aprs",
) {
    val host = PacketHost(decoder)
    private val publicationLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutable = MutableStateFlow(host.snapshot())
    val state = mutable.asStateFlow()

    fun clear() =
        synchronized(publicationLock) {
            host.clear()
            targets.clear(protocol)
            mutable.value = host.snapshot()
        }

    init {
        scope.launch {
            while (isActive) {
                try {
                    synchronized(publicationLock) {
                        host.poll()
                        val snapshot = host.snapshot()
                        if (protocol == "aprs") targets.sync(protocol, snapshot.reports)
                        mutable.value = snapshot
                    }
                } catch (_: Exception) {
                    host.invalidate("Packet host error")
                }
                delay(150)
            }
        }
    }
}
