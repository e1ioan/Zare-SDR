package dev.carpathian.sdr

import dev.carpathian.sdr.core.ReferenceIq
import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.IqWorkerRuntime
import dev.carpathian.sdr.core.decoders.voice.*
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.locks.LockSupport

/** Same recording and owner, with acquisition shimmed and both production JNI libraries loaded. */
object DmrRouteReplayCheck {
    private const val CENTER = 433_000_000L
    private const val RATE = 1_024_000

    private data class Result(
        val speech: Int,
        val keyed: Int,
        val audioDigest: List<Byte>,
        val calls: List<VoiceCallEvent>,
        val data: List<VoiceDataEvent>,
    )

    private fun waitFor(ready: () -> Boolean) {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (!ready()) {
            check(System.nanoTime() < deadline) { "DMR route progress timed out" }
            LockSupport.parkNanos(300_000)
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size in 2..3 || args.size == 5) {
            "Usage: recording voice|sms|rmc|keyed|muted [algorithmDecimal [keyId privateRawKeyFile]]"
        }
        val file = File(args[0])
        val expected = args[1]
        val reference = if (file.extension.equals("asdriq", true)) ReferenceIq.inspect(file) else null
        val center = reference?.config?.frequencyHz ?: CENTER
        val rate = reference?.config?.sampleRate ?: RATE
        val channel = center + (reference?.offsetHz?.toLong() ?: 100_000)
        val algorithm = args.getOrNull(2)?.toInt()
        val keyId = args.getOrNull(3)?.toInt() ?: 7
        val key = algorithm?.let {
            val size = VoiceKeySpec.keyBytes(it)
            require(size > 0 && keyId in 0..255)
            args.getOrNull(4)?.let { path ->
                File(path).inputStream().use { input -> input.readNBytes(size + 1) }
            } ?: ByteArray(size) { i -> i.toByte() }
        }
        val runtime = object : IqWorkerRuntime {}
        System.loadLibrary("sdr_dsp")
        VoiceHost({ source, first, ticket -> NativeDmrBackend(source, first, ticket) }, runtime).use { host ->
            val source = VoiceSource(IqClock("replay", "replay", rate, center), channel)
            fun run(usePool: Boolean): Result {
                val shim = if (usePool) DmrPoolBridgeCheck.create() else 0L
                host.beginSource("replay", usePool)
                host.setEnabled(true)
                if (algorithm != null && key != null)
                    check(host.loadKey(VoiceKeySpec(algorithm, keyId, channel), key).state == VoiceKeyLoadState.LOADED)
                val route = if (usePool) DmrPoolRoute(
                    host, "replay", shim, rate, 8, { center }, { (channel - center).toInt() },
                    { generation, hz -> generation == 7 && hz == center },
                    { System.err.println(it) }, runtime,
                ) else null
                var speech = 0
                var keyed = 0
                val digest = MessageDigest.getInstance("SHA-256")
                val data = mutableListOf<VoiceDataEvent>()
                val calls = mutableListOf<VoiceCallEvent>()
                fun drain() {
                    while (true) {
                        val delivery = host.pollAudio() ?: break
                        check(host.deliver(delivery) { frame ->
                            speech++
                            if (frame.call.decrypted) keyed++
                            digest.update("${frame.sample}:${frame.third}:${frame.pcmIndex}:${frame.call.copy(revision = 0)}".toByteArray())
                            for (sample in frame.copyPcm()) {
                                digest.update(sample.toByte())
                                digest.update((sample.toInt() shr 8).toByte())
                            }
                        })
                    }
                    for (event in host.drainDataEvents().events) check(host.deliverData(event) {
                        data += it.copy(revision = 0, sequence = 0)
                    })
                    calls += host.drainCallEvents().events.map {
                        it.copy(call = it.call.copy(revision = 0), sequence = 0)
                    }
                }
                try {
                    route?.start()
                    if (route != null) check(route.awaitReady())
                    var first = (1L shl 42) + 17
                    file.inputStream().buffered().use { input ->
                        if (reference != null) input.skipNBytes(reference.headerBytes.toLong())
                        while (true) {
                            val iq = input.readNBytes(32_768)
                            if (iq.isEmpty()) break
                            val prior = host.snapshot().inputNanos
                            if (usePool)
                                check(DmrPoolBridgeCheck.push(shim, iq, first, 7, false, rate, center))
                            else check(host.offer("replay", host.ticket(), iq, iq.size / 2, first, source))
                            first += iq.size / 2
                            waitFor { host.snapshot().inputNanos > prior }
                            check(host.snapshot().nextComplexSample == first)
                            drain()
                        }
                    }
                    if (route != null) route.finish(PoolRoute.Fence(7, first))
                    else host.endSource("replay", true)
                    waitFor { host.control().finished }
                    check(host.control().failure == null)
                    drain()
                    return Result(speech, keyed, digest.digest().toList(), calls, data)
                } finally {
                    route?.stop()
                    route?.awaitClosed()
                    if (usePool) DmrPoolBridgeCheck.destroy(shim)
                }
            }

            try {
                val legacy = run(false)
                val pooled = run(true)
                check(legacy == pooled) {
                    "A/B mismatch audio=${legacy.audioDigest == pooled.audioDigest} " +
                        "speech=${legacy.speech}/${pooled.speech} calls=${legacy.calls.size}/${pooled.calls.size} " +
                        "firstCallMismatch=${legacy.calls.zip(pooled.calls).indexOfFirst { (a, b) -> a != b }} " +
                        "data=${legacy.data == pooled.data}"
                }
                when (expected) {
                    "voice" -> check(pooled.speech > 0 && pooled.keyed == 0)
                    "sms" -> check(pooled.data.any { it.kind == VoiceDataKind.MESSAGE })
                    "rmc" -> check(pooled.data.any { it.kind == VoiceDataKind.LOCATION_REPORT })
                    "keyed" -> check(pooled.keyed > 0 && pooled.keyed == pooled.speech)
                    "muted" -> check(pooled.speech == 0)
                    else -> error("Unknown expected output")
                }
                println("PASS $expected A/B speech=${pooled.speech} keyed=${pooled.keyed} calls=${pooled.calls.size} data=${pooled.data.size}")
            } finally {
                key?.fill(0)
            }
        }
    }
}
