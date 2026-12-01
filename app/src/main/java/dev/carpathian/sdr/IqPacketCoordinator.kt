package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqPacketHost
import dev.carpathian.sdr.core.decoders.PacketOutput
import dev.carpathian.sdr.core.decoders.ais.AisIqDecoder
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class IqPacketCoordinator(
    val targets: ReceivedTargetRepository = ReceivedTargetRepository(),
    private val decoder: dev.carpathian.sdr.core.decoders.IqPacketDecoder = AisIqDecoder(),
    private val protocol: String = "ais",
) {
    private val publicationLock = Any()
    private var lastRevision = -1L
    @Volatile internal var signalRoute: (() -> Unit)? = null
    val host = IqPacketHost(decoder, publicationLock) { revision, event ->
        observeRevision(revision)
        targets.event(protocol, event)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutable = MutableStateFlow(host.snapshot())
    val state = mutable.asStateFlow()
    val status =
        state.map { it.status }.stateIn(scope, SharingStarted.Eagerly, mutable.value.status)

    internal fun accepts(rate: Int, center: Long) = decoder.accepts(rate, center)

    fun setEnabled(enabled: Boolean) {
        host.setEnabled(enabled)
        signalRoute?.invoke()
    }

    internal fun invalidate(reason: String) {
        host.invalidate(reason)
        signalRoute?.invoke()
    }

    fun clear() {
        synchronized(publicationLock) {
            host.clear()
            targets.clear(protocol)
            mutable.value = host.snapshot()
        }
        signalRoute?.invoke()
    }

    private fun observeRevision(revision: Long) {
        if (revision == lastRevision) return
        lastRevision = revision
        targets.event(protocol, PacketOutput.Gap("Source/queue discontinuity"))
    }

    init {
        scope.launch {
            while (isActive) {
                try {
                    host.poll()
                    synchronized(publicationLock) {
                        observeRevision(host.ticket())
                        targets.publish()
                        mutable.value = host.snapshot()
                    }
                } catch (_: Exception) {
                    host.invalidate("IQ packet host error")
                }
                delay(150)
            }
        }
    }
}
