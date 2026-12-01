import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest

/** Optional real-RF regression; the private recording is NOT distributed. No payload logging. */
object PrivateSmsCaptureCheck {
    private const val sha = "6b9193cd860514f6fbcdde0bc82fa5548a6d8c92cf7fa7b5d9715a1169bb4794"

    private fun waitFor(test: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!test() && System.nanoTime() < deadline) Thread.sleep(1)
        check(test()) { "worker timed out" }
    }

    private fun checkEvent(e: VoiceDataEvent, source: VoiceSource, origin: Long) {
        check(e.kind == VoiceDataKind.MESSAGE && e.format == VoiceDataFormat.MOTOROLA_TMS)
        check(e.text == "Nice to meet you" && e.validation == 15)
        check(e.protection == VoicePrivacy.CLEAR && e.reason == VoiceDataReason.NONE)
        check(e.radio == 6349L && e.destination == 9999L && e.group == false)
        check(e.color == 1 && e.slot == null && e.dpf == 2 && e.sap == 4)
        check(e.ipId == 42 && e.messageSequence == 12 && !e.duplicate)
        check(e.source == source && e.transmittedUtcMillis == null)
        check(e.first == VoiceDataPosition(origin + 1128529, 2))
        check(e.last == VoiceDataPosition(origin + 1558609, 2))
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val all = File(args.single()).readBytes()
        check(
            MessageDigest.getInstance("SHA-256").digest(all).joinToString("") {
                "%02x".format(it)
            } == sha
        )
        val h = DataInputStream(all.inputStream())
        check(String(h.readNBytes(8), Charsets.US_ASCII) == "ASDRIQ02")
        val rate = h.readInt()
        val center = h.readLong()
        h.readInt()
        val utc = h.readLong()
        val samples = h.readLong()
        check(rate == 1024000 && center == 446193750L && samples == 5120000L)
        check(all.size.toLong() == 67 + 2 * samples)
        val source = VoiceSource(IqClock("private-sms", "complete", rate, center, utc), center)
        var reference: VoiceDataStats? = null
        // Chunk-invariant decoded values and original clocks, including >32-bit input origins.
        for (origin in listOf(0L, (1L shl 33) + 17)) {
            var expected: List<VoiceDataEvent>? = null
            for (chunk in listOf(4096, 16384)) {
                val events = mutableListOf<VoiceDataEvent>()
                NativeDmrBackend(source, origin, 7).use { backend ->
                    var at = 0L
                    while (at < samples) {
                        val n = minOf(chunk.toLong(), samples - at).toInt()
                        val begin = 67 + (at * 2).toInt()
                        val b =
                            backend.process(
                                all.copyOfRange(begin, begin + 2 * n),
                                2 * n,
                                origin + at,
                                7,
                            )
                        check(b.frames.isEmpty() && b.events.isEmpty())
                        events += b.data
                        at += n
                    }
                    val terminal = backend.finishBatch(7)
                    events += terminal.data
                    check(events.size == 1 && events.single().revision == 7L)
                    checkEvent(events.single(), source, origin)
                    val stats = checkNotNull(terminal.dataDiagnostics)
                    check(stats == VoiceDataStats(headers = 1, packets = 1, messages = 1))
                    if (reference == null) reference = stats else check(reference == stats)
                    val repeated = backend.finishBatch(7)
                    check(repeated.data.isEmpty() && repeated.dataDiagnostics == stats)
                }
                if (expected == null) expected = events else check(expected == events)
            }
        }
        // The final on-air block starts around 1.495 s. Stop before it, never infer the tail.
        NativeDmrBackend(source, 0, 7).use { backend ->
            val stop = 149 * rate / 100
            var at = 0
            while (at < stop) {
                val n = minOf(16384, stop - at)
                val begin = 67 + at * 2
                check(
                    backend
                        .process(all.copyOfRange(begin, begin + n * 2), n * 2, at.toLong(), 7)
                        .data
                        .isEmpty()
                )
                at += n
            }
            val end = backend.finishBatch(7)
            check(
                end.data.isEmpty() &&
                    end.dataDiagnostics!!.incomplete == 1L &&
                    end.dataDiagnostics!!.messages == 0L
            )
        }
        VoiceHost({ s, first, ticket -> NativeDmrBackend(s, first, ticket) }).use { host ->
            host.setEnabled(true)
            host.beginSource(source.clock.sourceId)
            val events = mutableListOf<VoiceDataEvent>()
            fun drain() {
                for (e in host.drainDataEvents().events) {
                    check(host.deliverData(e) { events += e })
                }
            }
            var at = 0L
            var blocks = 0L
            while (at < samples) {
                val n = minOf(16384L, samples - at).toInt()
                val begin = 67 + (at * 2).toInt()
                check(
                    host.offer(
                        source.clock.sourceId,
                        host.ticket(),
                        all.copyOfRange(begin, begin + 2 * n),
                        n,
                        at,
                        source,
                    )
                )
                at += n
                ++blocks
                waitFor {
                    host.snapshot().nextComplexSample == at &&
                        host.snapshot().inputNanos >= at * 1_000_000_000L / rate - blocks
                }
                drain()
            }
            host.endSource(source.clock.sourceId, true)
            waitFor { host.control().finished }
            drain()
            check(events.size == 1 && events.single().sequence == 1L)
            checkEvent(events.single(), source, 0)
            check(host.snapshot().data.observedDiagnostics == reference)
            check(
                host.snapshot().data.lostEvents == 0L && host.snapshot().data.rejectedEvents == 0L
            )
            check(host.snapshot().overflow == 0L && host.control().failure == null)
            check(host.drainCallEvents().events.isEmpty() && !host.hasAudio())
            host.beginSource("replacement")
            check(!host.deliverData(events.single()) {})
        }
        println(
            "PASS real RF $sha: complete private TMS; JNI 2 chunks/2 origins; exact clocks; VoiceHost/final gate/EOF; truncated tail rejected; no voice/call events. Host only, no phone test."
        )
    }
}
