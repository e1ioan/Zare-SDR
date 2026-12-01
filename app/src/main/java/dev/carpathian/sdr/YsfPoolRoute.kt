package dev.carpathian.sdr

import dev.carpathian.sdr.core.*

internal fun RadioController.ysfRoute(
    s: ReceiverSession,
    config: RadioConfig,
    replay: RecordedIqSource?,
): PoolRoute<YsfSelection> {
    val host = YsfRuntime
    val rate = config.sampleRate
    val caps = s.source.capabilities
    val queue = ProcessingRates.queueBlocks(rate, caps.maxComplexSamplesPerBlock)
    var reader: YsfReader? = null
    var selected = host.ticket
    val route =
        PoolRoute(
            "YSF",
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
                                "YSF",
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
                    YsfSelection(host.ticket, center, offset)
                else null
            },
            attach = { plan ->
                selected = plan.ticket
                reader = null
                YsfReader(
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
                if (s.alive.get()) host.error(reader, selected, "YSF: $it")
                log("YSF: $it")
            },
        )
    s.ysfPool = route
    return route
}
