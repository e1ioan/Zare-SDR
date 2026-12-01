package dev.carpathian.sdr.core.decoders.ais

import java.io.File

/**
 * Offline CU8 harness. Long files are streamed; no app recorder limit applies. Bytes are
 * reassembled into I,Q pairs even across odd read boundaries.
 */
fun main(args: Array<String>) {
    require(args.size in 3..4) {
        "Usage: AisFileHarnessKt INPUT.cu8 RATE CENTER_HZ [READ_BYTES=32768]"
    }
    val file = File(args[0])
    val source = AisIqSource("file", "one", args[1].toInt(), args[2].toLong())
    val readBytes = if (args.size == 4) args[3].toInt() else 32768
    require(readBytes in 1..32768)
    val engine = AisIqEngine()
    val buffer = ByteArray(32769)
    var carry = 0
    var first = 0L
    var messages = 0
    var exported = 0
    fun accept(event: AisEvent) {
        if (event is AisEvent.Message) {
            messages++
            if (exported < 256) {
                val d =
                    when (val r = event.report) {
                        is AisReport.Dynamic -> r
                        is AisReport.Extended -> r.dynamic
                        else -> null
                    }
                val wire =
                    event.message.copyWire().joinToString("") { "%02x".format(it.toInt() and 255) }
                println(
                    "{\"protocol\":\"ais\",\"channel\":\"${event.channel.nmea}\",\"type\":${event.message.type},\"mmsi\":${event.message.mmsi},\"source\":\"file\",\"segment\":\"one\",\"sampleRate\":${source.sampleRate},\"hardwareCenterHz\":${source.hardwareCenterHz},\"observedSample\":${event.observedSample},\"signalSampleTwice\":${event.signalSampleTwice},\"receptionUtcMillis\":null,\"latitude\":${d?.position?.latitude},\"longitude\":${d?.position?.longitude},\"wireHex\":\"$wire\"}"
                )
                exported++
            }
        }
    }
    try {
        file.inputStream().buffered().use { input ->
            while (true) {
                val n = input.read(buffer, carry, readBytes)
                if (n < 0) break
                val available = n + carry
                val count = available / 2
                if (count > 0) {
                    for (event in engine.process(buffer, count, first, source)) accept(event)
                    first += count
                }
                carry = available % 2
                if (carry == 1) buffer[0] = buffer[available - 1]
            }
        }
        require(carry == 0) { "Truncated CU8 I,Q pair at EOF" }
        engine.finishRecovery().forEach(::accept)
        engine.finish()
        println(
            "{\"event\":\"end\",\"complexSamples\":$first,\"messages\":$messages,\"exported\":$exported,\"unexported\":${messages-exported}}"
        )
    } finally {
        engine.close()
    }
}
