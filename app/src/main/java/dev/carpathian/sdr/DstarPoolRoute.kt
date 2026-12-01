package dev.carpathian.sdr

import dev.carpathian.sdr.core.*

internal fun RadioController.dstarRoute(
    s: ReceiverSession,
    config: RadioConfig,
    replay: RecordedIqSource?,
): PoolRoute<DstarSelection> {
    val host = DstarRuntime
    val rate = config.sampleRate
    val caps = s.source.capabilities
    val queue = ProcessingRates.queueBlocks(rate, caps.maxComplexSamplesPerBlock)
    var reader: DstarReader? = null
    var selected = host.ticket
    val route =
        PoolRoute(
            "DSTAR",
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
                        DecoderEligibility.match(
                                "DSTAR",
                                DecoderSignal(
                                    center,
                                    center + offset,
                                    rate,
                                    width,
                                    state.value.receiver.mode,
                                ),
                            )
                            .eligible
                )
                    DstarSelection(host.ticket, center, offset)
                else null
            },
            attach = { plan ->
                selected = plan.ticket
                reader = null
                DstarReader(
                        s.wp1.handle,
                        "receiver-${s.id}",
                        plan,
                        rate,
                        queue,
                        replay,
                        receivedTargets,
                        ::log,
                    )
                    .also { reader = it }
            },
            currentInput = s::isPoolInputCurrent,
            onError = {
                if (s.alive.get()) host.error(reader, selected, "DSTAR: $it")
                log("DSTAR: $it")
            },
        )
    s.dstarPool = route
    return route
}
