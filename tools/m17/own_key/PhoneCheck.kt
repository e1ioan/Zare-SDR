package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.M17KeyProfile
import java.io.File

/**
 * Only the physical speaker is replaced. The pool, route, reader, runtime and archive are
 * production.
 */
object ReplayCheck {
    external fun take(): ShortArray

    @JvmStatic
    fun main(args: Array<String>) {
        val dir = File(args[0])
        val mode = args[1]
        val selected = mode != "none"
        val correct = mode == "correct"
        System.loadLibrary("sdr_dsp")
        val source = SigMfReplaySource(File(dir, "M17-own-key-phone.sigmf"))
        val settings = source.replayReceiver!!
        val center = source.replayConfig.frequencyHz
        val rate = source.replayConfig.sampleRate
        val stream =
            Wp1Stream(rate, source.capabilities.maxComplexSamplesPerBlock, center, 0, settings)
        M17Runtime.setEnabled(true)
        M17Runtime.limit(256)
        if (selected) {
            val k = ByteArray(16) { (it * 17).toByte() }
            if (!correct) k[15] = 0
            M17Runtime.selectKey(
                "test-only",
                M17KeyProfile.AES_128,
                k,
                center,
                M17Runtime.vaultRevision,
            )
            k.fill(0)
        }
        val targets = ReceivedTargetRepository()
        val errors = mutableListOf<String>()
        val protectedSamples = mutableListOf<Long>()
        val reports = mutableListOf<String>()
        val route =
            PoolRoute(
                "M17",
                { M17Selection(M17Runtime.ticket, center, 0) },
                {
                    M17Reader(
                        stream.handle,
                        "replay",
                        it,
                        rate,
                        16,
                        source,
                        targets,
                        reports::add,
                        protectedSamples::add,
                    )
                },
                { g, c -> g == 1 && c == center },
                errors::add,
            )
        val plain = File(dir, "phone-plain.txt").readLines().map { it.split(" ") }
        val expected = mutableListOf<Short>()
        val expectedAux = mutableListOf<ByteArray>()
        for (call in plain.groupBy { it[0] }.values) {
            if (call[0][2] == "1" && !selected) continue
            val high = call[0][1] == "2"
            val h = M17Speech.open(high)
            try {
                for (frame in call) {
                    val b = frame[3].chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                    if (!high) expectedAux.add(b.copyOfRange(8, 16))
                    val out = ShortArray(320)
                    M17Speech.decode(h, if (high) b else b.copyOf(8), out)
                    expected.addAll(out.asList())
                }
            } finally {
                M17Speech.close(h)
            }
        }
        try {
            route.start()
            check(route.awaitReady())
            source.stream(
                source.replayConfig,
                object : SdrSource.Listener {
                    override fun onReady(description: String) {}

                    override fun onIq(interleavedU8: ByteArray, count: Int) =
                        error("Missing typed input")

                    override fun onBlock(block: BorrowedIqBlock) {
                        stream.push(block, 1, center, settings, 0, 0, 0, 0)
                        M17Runtime.feed(1, 1f)
                    }
                },
            )
            check(route.finish(stream.eofFence()))
            check(errors.isEmpty())
            while (M17Runtime.hasAudio()) M17Runtime.feed(1, 1f)
            val actual = take()
            val view = M17Runtime.state.value
            check(view.current == null && view.rejected == 0L && view.audioDrops == 0L)
            check(view.calls.map { it.latest.link.encrypted } == listOf(false, true, true, false))
            check(view.calls.filter { it.latest.link.keyApplied }.size == if (selected) 2 else 0)
            check(actual.size == expected.size) {
                "$mode PCM samples ${actual.size} versus ${expected.size}; $reports"
            }
            if (correct || !selected) check(actual.contentEquals(expected.toShortArray()))
            else {
                check(!actual.contentEquals(expected.toShortArray()))
                val clearTail = plain.count { it[0] == "3" } * 320
                check(actual.takeLast(clearTail) == expected.takeLast(clearTail))
            }
            check(view.messages.size == expectedAux.size)
            if (correct)
                check(
                    view.messages.indices.all {
                        view.messages[it].data.bytes.contentEquals(expectedAux[it])
                    }
                )
            check(protectedSamples.isNotEmpty())
            check(protectedSamples.all { it in 7L * rate..21L * rate })
            check(targets.state.value.isEmpty())
            check(reports.any { "outputDrops=0 poolSkips=0" in it })
            println(
                "PASS phone archive $mode 4 calls, ${actual.size} PCM samples, ${view.messages.size} aux blocks, no positions, EOF drained once"
            )
        } finally {
            route.stop()
            route.awaitClosed()
            source.close()
            Wp1Native.close(stream.handle)
            M17Runtime.setEnabled(false)
        }
    }
}
