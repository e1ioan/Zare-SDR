package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import java.io.File
import java.time.Instant

object ReplayCheck {
    external fun take(): ShortArray

    @JvmStatic
    fun main(args: Array<String>) {
        val work = File(args[0])
        val variant = args[1]
        BuildConfig.DMR_VOICE_ENABLED = variant == "full"
        ExternalVoiceCodec.apiVersion =
            when (variant) {
                "api2" -> 2
                "v1" -> 1
                else -> 0
            }
        System.loadLibrary("sdr_dsp")
        val rate = 250000
        val center = 433000000L
        val offset = -17000
        val utc = Instant.parse("2026-01-02T03:04:05Z")
        val settings = ReceiverSettings(DemodMode.NFM)
        for (name in listOf("gps", "late", "invalid", "eof", "cancel")) {
            val bytes = File(work, (if (name == "cancel") "call" else name) + ".cu8").readBytes()
            val file = File(work, "$name.sigmf")
            file.outputStream().use { out ->
                SigMfArchive.write(
                    out,
                    (bytes.size / 2).toLong(),
                    SampleFormat.CU8,
                    rate,
                    "fixture",
                    "DSTAR",
                    settings,
                    offsetHz = offset,
                ) {
                    it.write(BorrowedIqBlock(bytes, bytes.size, SampleFormat.CU8, 0), center, utc)
                }
            }
            val source = SigMfReplaySource(file)
            check(source.replayOffsetHz == offset)
            val pool =
                Wp1Stream(
                    rate,
                    source.capabilities.maxComplexSamplesPerBlock,
                    center,
                    offset,
                    settings,
                )
            val targets = ReceivedTargetRepository()
            DstarRuntime.setEnabled(true)
            val before = DstarRuntime.state.value
            val plan = DstarSelection(DstarRuntime.ticket, center, offset)
            val active = java.util.concurrent.atomic.AtomicBoolean(true)
            val errors = mutableListOf<String>()
            val route =
                PoolRoute(
                    "DSTAR",
                    selection = { if (active.get()) plan else null },
                    attach = {
                        DstarReader(
                            pool.handle,
                            "replay",
                            it,
                            rate,
                            200,
                            source,
                            targets,
                            ::println,
                        )
                    },
                    currentInput = { g, hz -> active.get() && g == 1 && hz == center },
                    onError = errors::add,
                )
            fun drain() {
                while (DstarRuntime.hasAudio()) DstarRuntime.feed(1, 1f)
            }
            try {
                route.start()
                check(route.awaitReady())
                source.stream(
                    source.replayConfig,
                    object : SdrSource.Listener {
                        override fun onReady(description: String) {}

                        override fun onIq(interleavedU8: ByteArray, count: Int) =
                            error("Expected typed IQ")

                        override fun onBlock(block: BorrowedIqBlock) {
                            pool.push(block, 1, center, settings, offset, 0, 0, 0)
                            if (name != "cancel") drain()
                        }
                    },
                )
                if (name == "cancel") {
                    active.set(false)
                    DstarRuntime.setEnabled(false)
                    DstarRuntime.setEnabled(true)
                    route.stop()
                    route.awaitClosed()
                    drain()
                    check(take().isEmpty())
                    check(DstarRuntime.state.value.current == null)
                    println("PASS $variant cancel cleared pending speech and current call")
                    continue
                }
                check(route.finish(pool.eofFence())) { errors }
                check(errors.isEmpty() && DstarRuntime.state.value.current == null)
                drain()
                val pcm = take()
                val result = DstarRuntime.state.value
                val calls = result.calls.drop(before.calls.size)
                val messages = result.messages.drop(before.messages.size)
                if (name == "invalid") {
                    check(
                        calls.isEmpty() &&
                            messages.isEmpty() &&
                            targets.state.value.isEmpty() &&
                            pcm.isEmpty()
                    )
                } else {
                    val call = calls.single()
                    check(
                        call.start.header.my == "CT1TEST " &&
                            call.start.header.suffix == "ZARE" &&
                            call.start.header.rpt1 == "CT0TESTB"
                    )
                    check(call.lateEntry == (name == "late"))
                    check(call.start.sample >= 0 && call.start.fraction in 0..95999)
                    check(call.start.wall == utc.toEpochMilli() + call.start.sample * 1000 / rate)
                    check(call.end!!.sample > call.start.sample)
                    check(
                        call.reason ==
                            if (name == "eof") "End of recording" else "End of transmission"
                    )
                    check(messages.single().text == "ZARE DSTAR TEST 0123")
                    if (name == "gps") {
                        val track = targets.state.value.single()
                        check(
                            track.id == "dstar:CT1TEST" &&
                                track.trail.size == 1 &&
                                kotlin.math.abs(track.position!!.longitude + 8.6) < 1e-7
                        )
                    } else check(targets.state.value.isEmpty())
                    val samples =
                        when (name) {
                            "gps" -> 105 * 160
                            "eof" -> 63 * 160
                            else -> 24 * 160
                        }
                    if (variant in listOf("full", "api2"))
                        check(pcm.size == samples) {
                            "$name expected $samples PCM, got ${pcm.size}"
                        }
                    else check(pcm.isEmpty())
                    val output = File(work, "$name.pcm")
                    if (variant == "full")
                        output.writeBytes(
                            java.nio.ByteBuffer.allocate(2 * pcm.size)
                                .apply { asShortBuffer().put(pcm) }
                                .array()
                        )
                    if (variant == "api2")
                        check(
                            output
                                .readBytes()
                                .contentEquals(
                                    java.nio.ByteBuffer.allocate(2 * pcm.size)
                                        .apply { asShortBuffer().put(pcm) }
                                        .array()
                                )
                        )
                }
                println(
                    "PASS $variant $name calls=${calls.size} messages=${messages.size} targets=${targets.state.value.size} samples=${pcm.size}"
                )
            } finally {
                active.set(false)
                route.stop()
                route.awaitClosed()
                source.close()
                Wp1Native.close(pool.handle)
                DstarRuntime.setEnabled(false)
            }
        }
        if (variant == "api2") {
            val speech = DstarSpeech()
            val bits = ByteArray(11)
            check(speech.decode(bits, 0, 0, false) != null)
            ExternalVoiceCodec.stale = true
            check(speech.decode(bits, 0, 0, false) == null)
            check(speech.decode(bits, 0, 0, false) != null)
            ExternalVoiceCodec.apiVersion = 0
            ExternalVoiceCodec.generation++
            check(speech.decode(bits, 0, 0, false) == null)
            speech.end()
        } else check(ExternalVoiceCodec.requests == 0)
    }
}
