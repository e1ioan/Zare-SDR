import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest

/**
 * Optional private capture regression. No payload logging; these checksum-pinned captures are
 * incomplete.
 */
object DataCaptureCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        check(args.isNotEmpty())
        for (name in args) {
            val file = File(name)
            val all = file.readBytes()
            val sha =
                MessageDigest.getInstance("SHA-256").digest(all).joinToString("") {
                    "%02x".format(it)
                }
            val expected =
                when (sha) {
                    "79cd467e2d0a47ca094f724db44a9a64c8d6f6340f65788c64e4c21b3a793d47",
                    "060435626903e401bd7dc4b11eadc76075fe2c0e155f9857f265510b68e49568" -> 3L
                    "27f56b4257244013e51787f0b5c067ff85fa2861806fc29b06948eaa8c0f970a",
                    "d8d41e4b91f78318fadd405ff4ba444989099117df2cdd0c5f7eebaed493adc3" -> 1L
                    else -> error("Unknown private capture checksum")
                }
            val h = DataInputStream(all.inputStream())
            check(String(h.readNBytes(8), Charsets.US_ASCII) == "ASDRIQ02")
            val rate = h.readInt()
            val center = h.readLong()
            h.readInt()
            val utc = h.readLong()
            val samples = h.readLong()
            h.readBoolean()
            repeat(4) { h.readInt() }
            h.readBoolean()
            h.readInt()
            val agc = h.readBoolean()
            val offset = h.readInt()
            check(samples * 2 + 67 == all.size.toLong() && !agc)
            val source =
                VoiceSource(
                    IqClock("private-replay", file.name, rate, center, utc),
                    center + offset,
                )
            var reference: VoiceDataStats? = null
            for (chunk in listOf(4096, 16384)) {
                NativeDmrBackend(source, 0, 1).use { backend ->
                    var at = 0L
                    while (at < samples) {
                        val n = minOf(chunk.toLong(), samples - at).toInt()
                        val begin = 67 + (at * 2).toInt()
                        val b = backend.process(all.copyOfRange(begin, begin + n * 2), n * 2, at, 1)
                        check(b.data.isEmpty() && b.frames.isEmpty() && b.events.isEmpty())
                        at += n
                    }
                    val b = backend.finishBatch(1)
                    check(b.data.isEmpty())
                    val stats = checkNotNull(b.dataDiagnostics)
                    check(
                        stats.headers == expected &&
                            stats.incomplete == expected &&
                            stats.messages == 0L
                    )
                    check(
                        stats.packetCrcFailures == 0L &&
                            stats.nativeOutputDrops == 0L &&
                            stats.iqOutputDrops == 0L
                    )
                    if (reference == null) reference = stats else check(reference == stats)
                }
            }
            VoiceHost({ s, first, ticket -> NativeDmrBackend(s, first, ticket) }).use { host ->
                host.setEnabled(true)
                host.beginSource(source.clock.sourceId)
                var at = 0L
                var blocks = 0L
                while (at < samples) {
                    val n = minOf(16384L, samples - at).toInt()
                    val begin = 67 + (at * 2).toInt()
                    check(
                        host.offer(
                            source.clock.sourceId,
                            host.ticket(),
                            all.copyOfRange(begin, begin + n * 2),
                            n,
                            at,
                            source,
                        )
                    )
                    at += n
                    ++blocks
                    val deadline = System.nanoTime() + 5_000_000_000L
                    val expectedNanos = at * 1_000_000_000L / rate - blocks
                    while (
                        host.snapshot().inputNanos < expectedNanos && System.nanoTime() < deadline
                    ) Thread.sleep(1)
                    check(
                        host.snapshot().inputNanos >= expectedNanos &&
                            host.control().failure == null
                    )
                }
                host.endSource(source.clock.sourceId, true)
                val deadline = System.nanoTime() + 5_000_000_000L
                while (!host.control().finished && System.nanoTime() < deadline) Thread.sleep(1)
                check(host.control().finished && host.snapshot().data.diagnostics == reference)
                check(
                    host.drainDataEvents().events.isEmpty() &&
                        host.drainCallEvents().events.isEmpty()
                )
                check(host.snapshot().overflow == 0L && !host.hasAudio())
            }
            println(
                "PASS private RF $sha: JNI two chunks + VoiceHost/EOF; $expected headers/$expected incomplete/0 messages; FEC failures=${reference!!.fecFailures}"
            )
        }
    }
}
