package dev.carpathian.sdr

import dev.carpathian.sdr.core.RadioConfig
import dev.carpathian.sdr.core.RecordedIqSource

/** Receiver registration only; acquisition and source normalization remain unchanged. */
internal fun RadioController.balloonRoute(
    session: ReceiverSession,
    config: RadioConfig,
    replay: RecordedIqSource?,
): WenetPoolRoute {
    val host = BalloonRuntime.host
    host.beginSource("receiver-${session.id}")
    val route =
        WenetPoolRoute(
            session.wp1.handle,
            (config.sampleRate * 150L /
                    1000 /
                    session.source.capabilities.maxComplexSamplesPerBlock)
                .toInt()
                .coerceIn(8, 256),
            selection = {
                val ticket = host.ticket()
                val center = session.centerHz.get()
                val bandwidth =
                    minOf(
                        config.sampleRate,
                        session.source.capabilities
                            .modeFor(config.copy(frequencyHz = center))
                            ?.tunerFilterBandwidthHz ?: config.sampleRate,
                    )
                val profile = host.state.value.profile
                val offset = channelOffset
                val mask = BalloonMode.eligible(config.sampleRate, bandwidth, offset.toLong())
                host.updateCurrent(ticket, { session.alive.get() }) {
                    it.copy(
                        eligibleMask = mask,
                        status =
                            if (
                                !balloonAccepts(
                                    config.sampleRate,
                                    bandwidth,
                                    offset.toLong(),
                                    profile,
                                )
                            )
                                "${BalloonMode.label(profile)} unavailable at current input rate/bandwidth/offset"
                            else it.status,
                    )
                }
                if (
                    session.alive.get() &&
                        session.requestedCenter.get() == 0L &&
                        session.requestedGain.get() == null &&
                        host.current(ticket) &&
                        balloonAccepts(config.sampleRate, bandwidth, offset.toLong(), profile)
                )
                    WenetPoolRoute.Selection(
                        ticket,
                        profile,
                        config.sampleRate,
                        center,
                        offset,
                        bandwidth,
                    )
                else null
            },
            currentInput = session::isPoolInputCurrent,
            host = host,
            sourceId = "receiver-${session.id}",
            sourcePath = replay?.recordingPath.orEmpty(),
            onError = host::error,
        )
    host.signalRoute = route::signalControl
    session.balloonPool = route
    return route
}

internal fun balloonAccepts(rate: Int, bandwidth: Int, offset: Long, profile: Int = 0): Boolean {
    val center = 1_000_000_000L
    return dev.carpathian.sdr.core.DecoderEligibility.match(
            "BALLOON",
            dev.carpathian.sdr.core.DecoderSignal(
                center,
                center + offset,
                rate,
                bandwidth,
                dev.carpathian.sdr.core.DemodMode.NFM,
            ),
            balloonProfile = profile,
        )
        .eligible
}
