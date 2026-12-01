package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Production SigMF reader, IQ pool, JNI, reader, runtime and map. Only the speaker is a host sink.
 */
object ReplayCheck {
    external fun take(): ShortArray

    @JvmStatic
    fun main(args: Array<String>) {
        val work = File(args.single())
        System.loadLibrary("sdr_dsp")
        for ((name, fmt) in
            listOf(
                "dn" to SampleFormat.CU8,
                "vw" to SampleFormat.CS16_LE,
                "dw" to SampleFormat.CF32_LE,
                "cancel" to SampleFormat.CU8,
            )) {
            val rate = 250000
            val center = 433000000L
            val recordedOffset = -17000
            val raw = File(work, "$name.iq").readBytes()
            val recording = File(work, "$name.sigmf")
            val settings = ReceiverSettings(DemodMode.NFM)
            val utc = Instant.parse("2026-01-02T03:04:05Z")
            recording.outputStream().use { out ->
                SigMfArchive.write(
                    out,
                    (raw.size / fmt.bytesPerComplex).toLong(),
                    fmt,
                    rate,
                    "fixture",
                    "YSF",
                    settings,
                    offsetHz = recordedOffset,
                ) {
                    it.write(BorrowedIqBlock(raw, raw.size, fmt, 12345), center, utc)
                }
            }
            val source = SigMfReplaySource(recording)
            val offset = source.replayOffsetHz
            check(offset == recordedOffset)
            val stream =
                Wp1Stream(
                    rate,
                    source.capabilities.maxComplexSamplesPerBlock,
                    center,
                    offset,
                    settings,
                )
            val targets = ReceivedTargetRepository()
            val valid = AtomicBoolean(true)
            val errors = mutableListOf<String>()
            YsfRuntime.setEnabled(true)
            val before = YsfRuntime.state.value
            val plan = YsfSelection(YsfRuntime.ticket, center, offset)
            lateinit var reader: YsfReader
            val route =
                PoolRoute(
                    "YSF",
                    selection = { if (valid.get()) plan else null },
                    attach = {
                        YsfReader(stream.handle, "replay", it, rate, 24, source, targets, ::println)
                            .also { reader = it }
                    },
                    currentInput = { g, c -> valid.get() && g == 1 && c == center },
                    onError = errors::add,
                )
            fun drain() {
                while (YsfRuntime.hasAudio()) YsfRuntime.feed(1, 1f)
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
                            stream.push(block, 1, center, settings, offset, 0, 0, 0)
                            if (name != "cancel") drain()
                        }
                    },
                )
                if (name == "cancel") {
                    // Retire a binding with accepted, unplayed speech. Enable another owner
                    // immediately; output belonging to the first ticket cannot escape.
                    check(YsfRuntime.hasAudio())
                    val replacement =
                        Wp1Stream(
                            rate,
                            source.capabilities.maxComplexSamplesPerBlock,
                            center,
                            offset,
                            settings,
                        )
                    val newReader =
                        YsfReader(
                            replacement.handle,
                            "replacement",
                            plan,
                            rate,
                            24,
                            source,
                            targets,
                            ::println,
                        )
                    try {
                        // Two different source owners may briefly share a selection ticket.
                        // An old callback that already passed its pool gate must still be rejected.
                        val frame = YsfFrame(1, 0, 0, 0, 1, 7, 2, 42, null, null)
                        val identity = YsfIdentity("OLD")
                        val observed =
                            YsfObservation(
                                IqClock("old", "old", rate, center),
                                center,
                                100L,
                                0,
                                null,
                                identity,
                                frame,
                            )
                        val callsAfterBind = YsfRuntime.state.value.calls
                        val dataAfterBind = YsfRuntime.state.value.data
                        YsfRuntime.publish(
                            reader,
                            YsfEvent.Frame(frame, identity),
                            observed,
                            ShortArray(160) { 99 },
                            0,
                            targets,
                        ) {
                            true
                        }
                        YsfRuntime.publish(
                            reader,
                            YsfEvent.Data(byteArrayOf(1), identity, YsfFix(1.0, 2.0)),
                            observed,
                            null,
                            0,
                            targets,
                        ) {
                            true
                        }
                        valid.set(false)
                        route.stop()
                        route.awaitClosed()
                        drain()
                        check(
                            YsfRuntime.state.value.current == null &&
                                YsfRuntime.state.value.calls == callsAfterBind
                        )
                        check(
                            YsfRuntime.state.value.data == dataAfterBind &&
                                take().isEmpty() &&
                                targets.state.value.isEmpty()
                        )
                        println(
                            "PASS source replacement on same ticket: old speaker, call, data and map callbacks rejected"
                        )
                        YsfRuntime.publish(
                            newReader,
                            YsfEvent.Frame(frame, identity),
                            observed,
                            ShortArray(160) { 99 },
                            0,
                            targets,
                        ) {
                            true
                        }
                        check(YsfRuntime.hasAudio())
                        YsfRuntime.setEnabled(false)
                        YsfRuntime.setEnabled(true)
                        drain()
                        check(take().isEmpty() && targets.state.value.isEmpty())
                        println("PASS immediate disable/enable: queued old speech discarded")
                    } finally {
                        newReader.retire()
                        newReader.detach()
                        newReader.release()
                        Wp1Native.close(replacement.handle)
                    }
                } else {
                    check(route.finish(stream.eofFence())) { errors }
                    check(errors.isEmpty())
                    drain()
                    val pcm = take()
                    val observed = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                    pcm.forEach { observed.putShort(it) }
                    check(observed.array().contentEquals(File(work, "$name.pcm").readBytes())) {
                        "$name speaker received ${pcm.size} samples"
                    }
                    val view = YsfRuntime.state.value
                    val calls = view.calls.drop(before.calls.size)
                    check(view.current == null && calls.size == if (name == "dw") 0 else 1) {
                        "$name calls ${calls.size}"
                    }
                    if (calls.isNotEmpty()) {
                        val call = calls.single()
                        check(
                            call.start.identity.source == "TEST1" &&
                                call.latest.identity.source == "TEST1"
                        )
                        check(call.end != null && call.end.sample >= call.latest.sample)
                        if (name == "vw")
                            check(call.end.sample == 12345L + raw.size / fmt.bytesPerComplex)
                        check(
                            call.start.clock.sourceId == "replay" &&
                                call.start.hz == center + offset
                        )
                        check(call.start.wall in utc.toEpochMilli() + 9..utc.toEpochMilli() + 11)
                    }
                    val messages = view.data.drop(before.data.size)
                    if (name == "dw") {
                        val msg = messages.single()
                        check(msg.bytes.contentEquals(ByteArray(60) { it.toByte() }))
                        check(
                            msg.at.identity.sourceId == "00042" &&
                                msg.at.identity.destinationId == "00013"
                        )
                    }
                    if (name == "dn") {
                        val target = targets.state.value.single()
                        check(target.id == "ysf:TEST1" && target.trail.size == 1)
                        check(messages.size == 2 && messages.all { it.fix != null })
                    } else check(targets.state.value.isEmpty())
                    println(
                        "PASS USB-free SigMF $name $fmt: calls=${calls.size} messages=${messages.size} speaker=${pcm.size} trackPoints=${targets.state.value.sumOf {it.trail.size}}"
                    )
                }
            } finally {
                valid.set(false)
                route.stop()
                route.awaitClosed()
                source.close()
                Wp1Native.close(stream.handle)
                YsfRuntime.setEnabled(false)
            }
        }
    }
}
