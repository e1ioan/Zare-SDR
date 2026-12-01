package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*

/** Supply production host modem records for the synthetic DN call on stdin. */
object NoCodecCheck {
    private fun bytes(hex: String) =
        if (hex == "-") byteArrayOf()
        else hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @JvmStatic
    fun main(args: Array<String>) {
        val rate = 250000
        val clock = IqClock("test", "dn", rate, 433000000)
        val targets = ReceivedTargetRepository()
        val owner = Any()
        val protocol = YsfProtocol(rate)
        val modes = mutableSetOf<Int>()
        var latest: YsfObservation? = null
        YsfRuntime.setEnabled(true)
        YsfRuntime.bind(owner, YsfRuntime.ticket)
        generateSequence(::readLine).forEach { line ->
            val parts = line.split(" ")
            if (parts[0] == "1") {
                val raw = ByteArray(46)
                bytes(parts[3]).copyInto(raw)
                for (n in 0..1) {
                    val channel = bytes(parts[4 + n])
                    raw[4 + n] = channel.size.toByte()
                    channel.copyInto(raw, 6 + 20 * n)
                }
                val sample = parts[1].toLong()
                protocol.accept(YsfFrame.fromNative(raw), sample) { event ->
                    if (event is YsfEvent.Frame) {
                        modes.add(event.fields.dt)
                        latest =
                            YsfObservation(
                                clock,
                                432983000,
                                sample,
                                parts[2].toInt(),
                                null,
                                event.identity,
                                event.fields,
                            )
                    }
                    YsfRuntime.publish(owner, event, latest, null, 0, targets) { true }
                }
            } else {
                protocol.reject { YsfRuntime.publish(owner, it, latest, null, 0, targets) { true } }
            }
        }
        protocol.end(false) { YsfRuntime.publish(owner, it, latest, null, 0, targets) { true } }
        val state = YsfRuntime.state.value
        check(modes == setOf(0, 2) && state.calls.single().latest.identity.source == "TEST1")
        check(state.data.size == 2 && state.data.all { it.fix != null })
        check(targets.state.value.single().trail.size == 1 && !YsfRuntime.hasAudio())
        println(
            "No codec: 1 call, both DN modes, 2 validated position reports, 1 track point, no audio"
        )
    }
}
