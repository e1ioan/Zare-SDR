package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

object ReplayCheck {
    external fun take(): ShortArray

    @JvmStatic
    fun main(args: Array<String>) {
        val vectors = File(args[0])
        checkFrames(File(args[1]), vectors)
        val work = File(args[2])
        System.loadLibrary("sdr_dsp")
        checkPublicationGates()
        for ((name, format, rate) in
            listOf(
                Triple("3200", SampleFormat.CU8, 250000),
                Triple("1600", SampleFormat.CS16_LE, 2048000),
                Triple("sms", SampleFormat.CU8, 1024000),
                Triple("float", SampleFormat.CF32_LE, 1536000),
                Triple("privacy", SampleFormat.CU8, 250000),
                Triple("live", SampleFormat.CS16_LE, 2048000),
            )) {
            val raw = File(work, "$name.iq").readBytes()
            val recording = File(work, "$name.sigmf")
            val center = 433000000L
            val settings = ReceiverSettings(DemodMode.NFM)
            val origin = 12345L
            val utc = java.time.Instant.parse("2026-01-02T03:04:05.000Z")
            recording.outputStream().use { out ->
                SigMfArchive.write(
                    out,
                    (raw.size / format.bytesPerComplex).toLong(),
                    format,
                    rate,
                    "fixture",
                    "M17 test",
                    settings,
                ) {
                    it.write(BorrowedIqBlock(raw, raw.size, format, origin), center, utc)
                }
            }
            val source = SigMfReplaySource(recording)
            val stream =
                Wp1Stream(rate, source.capabilities.maxComplexSamplesPerBlock, center, 0, settings)
            M17Runtime.setEnabled(true)
            val plan = M17Selection(M17Runtime.ticket, center, 0)
            val targets = ReceivedTargetRepository()
            val valid = AtomicBoolean(true)
            val errors = mutableListOf<String>()
            val reports = mutableListOf<String>()
            val live = name == "live"
            val started = System.currentTimeMillis()
            val initialMessages = M17Runtime.state.value.messages.size
            val initialCalls = M17Runtime.state.value.calls.size
            val route =
                PoolRoute(
                    "M17",
                    selection = { if (valid.get()) plan else null },
                    attach = {
                        M17Reader(
                            stream.handle,
                            if (live) "synthetic-live" else "replay",
                            it,
                            rate,
                            16,
                            source.takeUnless { live },
                            targets,
                            reports::add,
                        )
                    },
                    currentInput = { g, c -> valid.get() && g == 1 && c == center },
                    onError = errors::add,
                )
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
                            stream.push(block, 1, center, settings, 0, 0, 0, 0)
                        }
                    },
                )
                check(route.finish(stream.eofFence())) { "EOF $errors" }
                check(errors.isEmpty())
                check(M17Runtime.state.value.current == null)
                val new = M17Runtime.state.value.calls.drop(initialCalls)
                check(new.size == if (live) 25 else if (name == "privacy") 3 else 1) {
                    "$name calls=$new"
                }
                if (live) {
                    check(new.first().start.observedMillis in started..System.currentTimeMillis())
                    val messages = M17Runtime.state.value.messages.drop(initialMessages)
                    check(
                        messages.size == 25 &&
                            messages.all {
                                it.data.sms == "ZARE M17 Porto - independent SMS fixture"
                            }
                    )
                } else
                    check(
                        new.first().start.observedMillis in
                            utc.toEpochMilli() + 39..utc.toEpochMilli() + 43
                    )
                check(
                    targets.state.value.single().id == "m17:YO2ZAR" &&
                        targets.state.value.single().trail.size == 1
                )
                if (name == "sms")
                    check(
                        M17Runtime.state.value.messages.last().data.sms ==
                            "ZARE M17 Porto - independent SMS fixture"
                    )
                while (M17Runtime.hasAudio()) M17Runtime.feed(1, 1f)
                val pcm = take()
                if (name in listOf("1600", "3200", "float")) {
                    val bytes = ByteBuffer.allocate(2 * pcm.size).order(ByteOrder.LITTLE_ENDIAN)
                    pcm.forEach { bytes.putShort(it) }
                    check(
                        bytes
                            .array()
                            .contentEquals(
                                File(vectors, if (name == "float") "3200.pcm" else "$name.pcm")
                                    .readBytes()
                            )
                    ) {
                        "$name EOF samples=${pcm.size}"
                    }
                } else check(pcm.size == if (name == "privacy") 320 else 0)
                check("outputDrops=0 poolSkips=0" in reports.single())
                if (live)
                    println(
                        "PASS paced synthetic live 2.048 MS/s CS16, 25/25 SMS, samples=${raw.size / format.bytesPerComplex}, ${reports.single()}"
                    )
                else
                    println(
                        "PASS USB-free SigMF $name, source clock/UTC, shared map, call end, EOF PCM ${pcm.size}. ${reports.single()}"
                    )
            } finally {
                valid.set(false)
                route.stop()
                route.awaitClosed()
                source.close()
                Wp1Native.close(stream.handle)
                M17Runtime.setEnabled(false)
            }
        }
    }
}
