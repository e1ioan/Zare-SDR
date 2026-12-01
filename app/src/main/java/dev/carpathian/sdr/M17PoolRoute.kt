package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.*
import kotlin.math.abs

internal fun RadioController.m17Route(
    s: ReceiverSession,
    config: RadioConfig,
    replay: RecordedIqSource?,
): PoolRoute<M17Selection> {
    val host = M17Runtime
    val rate = config.sampleRate
    val caps = s.source.capabilities
    val queue = ProcessingRates.queueBlocks(rate, caps.maxComplexSamplesPerBlock)
    val route =
        PoolRoute(
            "M17",
            selection = {
                val center = s.centerHz.get()
                val offset = channelOffset
                val width =
                    caps.modeFor(config.copy(frequencyHz = center))?.usableBandwidthHz ?: rate
                if (
                    s.alive.get() &&
                        host.state.value.enabled &&
                        s.requestedCenter.get() == 0L &&
                        s.requestedGain.get() == null &&
                        ProcessingRates.m17(rate) &&
                        abs(offset.toLong()) + 4500 <= minOf(rate, width) / 2L
                )
                    M17Selection(host.ticket, center, offset)
                else null
            },
            attach = { plan ->
                M17Reader(
                    s.wp1.handle,
                    "receiver-${s.id}",
                    plan,
                    rate,
                    queue,
                    replay,
                    receivedTargets,
                    ::log,
                    observeProtected = { sample ->
                        (s.capture.get() as? SigMfCapture)?.observeM17Encryption(sample)
                    },
                )
            },
            currentInput = s::isPoolInputCurrent,
            onError = {
                if (s.alive.get() && host.state.value.enabled) host.error("M17: $it")
                log("M17: $it")
            },
        )
    s.m17Pool = route
    return route
}
