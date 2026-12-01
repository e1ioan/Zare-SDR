import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import java.io.File

object UnverifiedBridgeCheck {
    private fun decode(
        file: File,
        chunk: Int,
        enabled: Boolean,
    ): Triple<List<VoiceDataEvent>, List<String>, VoiceDataStats?> {
        val origin = (1L shl 33) + 17
        val source = VoiceSource(IqClock("review", "segment", 1024000, 433000000), 433100000)
        val backend = NativeDmrBackend(source, origin, 1)
        val verified = mutableListOf<VoiceDataEvent>()
        val review = mutableListOf<String>()
        var diagnostics: VoiceDataStats? = null
        var through = origin
        fun append(batch: VoiceBatch) {
            diagnostics = batch.dataDiagnostics ?: diagnostics
            verified += batch.data
            for (f in batch.unverified) {
                check(
                    enabled &&
                        f.revision == 1L &&
                        f.first.sample >= origin &&
                        f.last.sample < through
                )
                check(f.copyRaw().size in 1..1524)
                review +=
                    "${f.check}:${f.first}:${f.last}:${f.slot}:${f.color}:${f.radio}:${f.destination}:${f.rawHex()}"
            }
        }
        try {
            backend.configure(VoiceOptions(showUnverifiedFrames = enabled))
            file.inputStream().use { input ->
                val bytes = ByteArray(chunk * 2)
                while (true) {
                    val n = input.read(bytes)
                    if (n < 0) break
                    check(n % 2 == 0)
                    val first = through
                    through += n / 2
                    append(backend.process(bytes, n, first, 1))
                }
            }
            append(backend.finishBatch(1))
            backend.setShowUnverifiedFrames(false)
            check(backend.finishBatch(1).unverified.isEmpty())
            return Triple(verified, review, diagnostics)
        } finally {
            backend.close()
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val work = File(args.single())
        for (name in
            listOf(
                "data-gnss-bad-crc-ms-1024000.cu8",
                "data-protected-ms-1024000.cu8",
                "data-ms-1024000.cu8",
            )) {
            val file = File(work, name)
            val off = decode(file, 4096, false)
            val on = decode(file, 4096, true)
            val fragmented = decode(file, 16384, true)
            check(
                off.second.isEmpty() &&
                    off.first == on.first &&
                    off.third == on.third &&
                    on == fragmented
            )
            if (name.contains("bad-crc")) {
                check(on.first.isEmpty() && on.second.size == 3)
                check(on.second.all { it.startsWith("PACKET_CRC:") })
            }
            if (name.contains("protected")) check(on.second.any { it.startsWith("FEC:") })
            println(
                "PASS review JNI $name: verified=${on.first.size}, separate failed=${on.second.size}, default-off, chunk parity, original clocks, EOF"
            )
        }
    }
}
