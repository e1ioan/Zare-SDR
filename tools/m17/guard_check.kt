package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*

internal fun checkPublicationGates() {
    val state = M17Runtime
    val targets = ReceivedTargetRepository()
    state.setEnabled(true)
    val owner = Any()
    state.bind(owner, state.ticket, "live", 433000000)
    val link = M17Link("YO2ZAR", "@ALL", 5, M17Fix(0.0, 0.0, null, null, null, null))
    val at =
        M17Observation(IqClock("live", "s1", 250000, 433000000), 433000000, 1000, 0, 1234, link)
    val before = state.state.value
    var current = true
    val gate = { current }
    state.publish(owner, M17Event.Link(link), at, null, targets, gate)
    state.publish(owner, M17Event.Voice(true, ByteArray(16)), at, ShortArray(320), targets, gate)
    check(state.hasAudio())
    current = false
    state.feed(1, 1f)
    check(ReplayCheck.take().isEmpty())
    state.publish(owner, M17Event.Data(5, byteArrayOf(0), "stale"), at, null, targets, gate)
    state.publish(
        owner,
        M17Event.Link(link.copy(source = "STALE")),
        at.copy(link = link.copy(source = "STALE")),
        null,
        targets,
        gate,
    )
    check(
        state.state.value.messages == before.messages &&
            targets.state.value.single().id == "m17:YO2ZAR"
    )
    state.invalidate(owner)
    check(state.state.value.current == null && !state.hasAudio())
    val newer = Any()
    state.bind(newer, state.ticket, "other", 433000000)
    state.publish(owner, M17Event.Link(link), at, null, targets, { true })
    check(state.state.value.current == null)
    state.publish(newer, M17Event.Link(link), at, null, targets, { true })
    state.publish(
        newer,
        M17Event.Voice(true, ByteArray(16)),
        at,
        ShortArray(320),
        targets,
        { true },
    )
    state.setEnabled(false)
    check(!state.hasAudio() && state.state.value.current == null)
    state.setEnabled(true)
    state.publish(newer, M17Event.Link(link), at, null, targets, { true })
    check(state.state.value.current == null)
    state.setEnabled(false)
    println(
        "PASS stale epoch at speaker/map/history delivery, source replacement, disable, stop/restart"
    )
}
