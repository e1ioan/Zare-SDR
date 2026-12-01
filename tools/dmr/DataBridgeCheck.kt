import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import java.io.File

/** Production JNI/backend/worker on host JVM. Generated RF only; never a phone test. */
object DataBridgeCheck {
    private val origin = (1L shl 33) + 17

    private fun source(rate: Int = 1024000) =
        VoiceSource(IqClock("data-jni", "segment", rate, 433000000, 123456789), 433100000)

    private fun waitFor(test: () -> Boolean) {
        val until = System.nanoTime() + 10_000_000_000L
        while (!test() && System.nanoTime() < until) Thread.sleep(1)
        check(test()) { "worker timed out" }
    }

    private fun decode(
        file: File,
        rate: Int,
        chunk: Int,
        expectedHeaders: Long = 3,
        allowInvalid: Boolean = false,
    ): List<VoiceDataEvent> {
        val result = mutableListOf<VoiceDataEvent>()
        val source = source(rate)
        NativeDmrBackend(source, origin, 7).use { backend ->
            backend.configure(VoiceOptions(allowInvalidNmeaChecksum = allowInvalid))
            var at = origin
            file.inputStream().use { stream ->
                val bytes = ByteArray(chunk * 2)
                while (true) {
                    val n = stream.readNBytes(bytes, 0, bytes.size)
                    if (n == 0) break
                    val batch = backend.process(bytes, n, at, 7)
                    check(batch.frames.isEmpty() && batch.events.isEmpty())
                    result += batch.data
                    at += n / 2
                }
            }
            val terminal = backend.finishBatch(7)
            result += terminal.data
            check(terminal.dataDiagnostics!!.headers == expectedHeaders)
            if (expectedHeaders == 2L) check(terminal.dataDiagnostics!!.fecFailures == 1L)
            check(backend.finishBatch(7).data.isEmpty())
            for (e in result) {
                check(e.source == source && e.revision == 7L)
                check(e.first.sample >= origin && e.first <= e.last && e.last.sample < at)
                check(e.radio == 12345L && e.destination == 54321L && e.color == 3)
                check(
                    e.transmittedUtcMillis == null &&
                        e.source.clock.sampleZeroUtcMillis == 123456789L
                )
            }
        }
        return result
    }

    private fun nativeBounds(file: File) {
        val d = NativeDmr
        val bytes = file.readBytes()
        fun handle() = d.open("data-jni", "segment", 1024000, 433000000, 433100000, origin, 7)
        fun feed(h: Long, first: Long) {
            var p = 0
            while (p < bytes.size) {
                val n = minOf(32768, bytes.size - p)
                check(d.process(h, bytes.copyOfRange(p, p + n), n, first + p / 2, 7))
                p += n
            }
        }
        var h = handle()
        val fields = LongArray(28)
        val text = ByteArray(4096)
        val stats = LongArray(18)
        try {
            repeat(12) { feed(h, origin + it * (bytes.size / 2L)) }
            d.finish(h, 7)
            d.finish(h, 7)
            d.dataDiagnostics(h, stats)
            check(stats[10] == 36L && stats[14] == 4L)
            check(!d.readData(h, 6, fields, text))
            var rejected = false
            try {
                d.readData(h, 7, LongArray(27), text)
            } catch (_: IllegalStateException) {
                rejected = true
            }
            check(rejected) { "accepted short metadata" }
            rejected = false
            try {
                d.readData(h, 7, fields, ByteArray(4095))
            } catch (_: IllegalStateException) {
                rejected = true
            }
            check(rejected) { "accepted short text" }
            var count = 0
            while (d.readData(h, 7, fields, text)) {
                ++count
                check(fields[24] == 7L)
            }
            check(count == 32 && !d.process(h, ByteArray(2), 2, origin, 7))
        } finally {
            d.close(h)
        }
        // Unread JNI cache must retire on key change AND on an IQ source gap.
        for (keyChange in listOf(true, false)) {
            h = handle()
            try {
                feed(h, origin)
                check(d.readData(h, 7, fields, text))
                if (keyChange) d.setKey(h, 0x24, 3, ByteArray(16))
                else
                    check(
                        d.process(h, ByteArray(128) { 127 }, 128, origin + bytes.size / 2 + 100, 7)
                    )
                check(!d.readData(h, 7, fields, text))
                d.dataDiagnostics(h, stats)
                check(stats[15] == 2L)
            } finally {
                d.close(h)
            }
        }
    }

    private fun worker(
        file: File,
        privateMessage: Boolean = false,
        format: VoiceDataFormat = VoiceDataFormat.MOTOROLA_TMS,
    ) {
        val source = source()
        val data = mutableListOf<VoiceDataEvent>()
        VoiceHost({ s, first, ticket -> NativeDmrBackend(s, first, ticket) }).use { host ->
            host.setEnabled(true)
            host.beginSource(source.clock.sourceId)
            var at = origin
            var blocks = 0L
            file.inputStream().use { stream ->
                val bytes = ByteArray(32768)
                while (true) {
                    val n = stream.readNBytes(bytes, 0, bytes.size)
                    if (n == 0) break
                    check(
                        host.offer(source.clock.sourceId, host.ticket(), bytes, n / 2, at, source)
                    )
                    // Wait for publication, not queue removal.
                    at += n / 2
                    ++blocks
                    waitFor {
                        host.snapshot().nextComplexSample == at &&
                            host.snapshot().inputNanos >=
                                (at - origin) * 1_000_000_000L / source.clock.sampleRate - blocks
                    }
                    data += host.drainDataEvents().events
                }
            }
            host.endSource(source.clock.sourceId, true)
            waitFor { host.control().finished }
            data += host.drainDataEvents().events
            check(data.size == 3 && data.map { it.sequence } == listOf(1L, 2L, 3L))
            check(
                data.all {
                    (if (format == VoiceDataFormat.NMEA_RMC)
                        it.location?.fixValidity == VoiceFixValidity.VALID && it.text != null
                    else it.text == "DATA TEST 001") &&
                        it.slot == null &&
                        it.group == !privateMessage &&
                        it.format == format
                }
            )
            check(
                host.snapshot().data.observedDiagnostics.messages ==
                    if (format == VoiceDataFormat.NMEA_RMC) 0L else 3L
            )
            check(host.snapshot().data.lostEvents == 0L && host.snapshot().overflow == 0L)
            check(host.drainCallEvents().events.isEmpty() && !host.hasAudio())
            check(host.deliverData(data.last()) {})
            host.beginSource("replacement")
            check(!host.deliverData(data.last()) {})
        }
    }

    private fun incompleteEof(file: File) {
        val bytes = file.readBytes().copyOf(1024000 * 17 / 100 * 2)
        NativeDmrBackend(source(), origin, 7).use { backend ->
            var p = 0
            var last: VoiceBatch? = null
            while (p < bytes.size) {
                val n = minOf(32768, bytes.size - p)
                last = backend.process(bytes.copyOfRange(p, p + n), n, origin + p / 2, 7)
                check(last.data.isEmpty())
                p += n
            }
            check(last!!.dataDiagnostics!!.headers == 1L && last.dataDiagnostics!!.incomplete == 0L)
            val terminal = backend.finishBatch(7)
            check(terminal.data.isEmpty() && terminal.dataDiagnostics!!.incomplete == 1L)
            check(backend.finishBatch(7).dataDiagnostics!!.incomplete == 1L)
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val work = File(args.single())
        check(NativeDmr.dataApiVersion() == VoiceDataEvent.ABI_VERSION)
        for (profile in
            listOf(
                "valid",
                "terminated",
                "void",
                "zero",
                "south-east",
                "bad-nmea",
                "bad-crc",
                "wrong-port",
                "malformed",
            )) {
            for (mode in listOf("ms", "bs")) for (chunk in listOf(4096, 16384)) {
                val events =
                    decode(File(work, "data-gnss-$profile-$mode-1024000.cu8"), 1024000, chunk)
                if (profile == "bad-crc") check(events.isEmpty())
                else {
                    check(events.size == 3)
                    for (e in events) {
                        if (profile in listOf("wrong-port", "malformed")) check(e.location == null)
                        else {
                            val p = checkNotNull(e.location)
                            check(
                                e.kind == VoiceDataKind.LOCATION_REPORT &&
                                    e.validation == (if (profile == "bad-nmea") 3 else 19) &&
                                    e.text != null
                            )
                            check(p.nmeaChecksumValid == (profile != "bad-nmea"))
                            val table = DmrTargetTable()
                            check(
                                table.accept(DmrPacketReport(e, "generated")) ==
                                    (!e.duplicate && profile != "void")
                            )
                            if (profile == "void")
                                check(
                                    p.fixValidity == VoiceFixValidity.INVALID && p.latitude == null
                                )
                            if (profile == "zero") check(p.latitude == 0.0 && p.longitude == 0.0)
                            if (profile == "south-east")
                                check(p.latitude == -41.0 && p.longitude == 8.0)
                        }
                    }
                }
            }
        }
        for (profile in listOf("valid", "bad-nmea", "bad-crc", "malformed", "wrong-port", "void")) {
            val events =
                decode(
                    File(work, "data-gnss-$profile-ms-1024000.cu8"),
                    1024000,
                    16384,
                    allowInvalid = true,
                )
            if (profile == "bad-crc") check(events.isEmpty())
            else
                for (e in events) {
                    if (profile in listOf("malformed", "wrong-port")) check(e.location == null)
                    else {
                        val p = checkNotNull(e.location)
                        check(p.nmeaChecksumValid == (profile != "bad-nmea"))
                        check(e.validation == if (profile == "bad-nmea") 3 else 19)
                        if (profile == "void") check(p.latitude == null)
                    }
                }
        }
        println(
            "PASS legacy option ignored: packet CRC governs admission; coordinate structure and fix checks retained"
        )
        println(
            "PASS 36 generated GNSS JNI cases: framing/checksum/CRC, valid/void/zero/hemispheres, unsupported ports, malformed coordinates, chunking and map conversion"
        )
        for (profile in
            listOf(
                "",
                "length-delimited-",
                "private-valid-",
                "private-length-delimited-",
                "dsms-",
                "hsms-",
                "dsms-private-",
                "hsms-private-",
            )) for (mode in listOf("ms", "bs")) for (rate in listOf(1024000, 2048000)) {
            val format =
                when {
                    profile.startsWith("dsms") -> VoiceDataFormat.ETSI_UDP_TEXT
                    profile.startsWith("hsms") -> VoiceDataFormat.BAOFENG_H_SMS
                    else -> VoiceDataFormat.MOTOROLA_TMS
                }
            val mask = if (format == VoiceDataFormat.MOTOROLA_TMS) 15 else 3
            val a = decode(File(work, "data-$profile$mode-$rate.cu8"), rate, 4096)
            val b = decode(File(work, "data-$profile$mode-$rate.cu8"), rate, 16384)
            check(a == b && a.size == 3)
            check(
                a.all {
                    (if (format == VoiceDataFormat.NMEA_RMC)
                        it.location?.fixValidity == VoiceFixValidity.VALID && it.text != null
                    else it.text == "DATA TEST 001") &&
                        it.group == !profile.contains("private") &&
                        it.format == format &&
                        it.validation == mask &&
                        it.protection == VoicePrivacy.CLEAR &&
                        (it.slot == null) == (mode == "ms")
                }
            )
        }
        val unicode = decode(File(work, "data-unicode-ms-1024000.cu8"), 1024000, 4096)
        check(unicode.size == 3 && unicode.all { it.text == "Porto șț 📡" })
        for (kind in listOf("dsms", "hsms")) {
            val events = decode(File(work, "data-$kind-unicode-ms-1024000.cu8"), 1024000, 4096)
            check(events.size == 3 && events.all { it.text == "Porto șț 📡" && it.validation == 3 })
        }
        // This generated mobile pattern has one rejected FEC header; do not weaken FEC for a test.
        val protected = decode(File(work, "data-protected-ms-1024000.cu8"), 1024000, 4096, 2)
        check(
            protected.size == 2 &&
                protected.all {
                    it.kind == VoiceDataKind.UNSUPPORTED &&
                        it.protection == VoicePrivacy.PROTECTED &&
                        it.text == null
                }
        )
        nativeBounds(File(work, "data-ms-1024000.cu8"))
        incompleteEof(File(work, "data-ms-1024000.cu8"))
        worker(File(work, "data-gnss-valid-ms-1024000.cu8"), true, VoiceDataFormat.NMEA_RMC)
        worker(File(work, "data-ms-1024000.cu8"))
        incompleteEof(File(work, "data-length-delimited-ms-1024000.cu8"))
        worker(File(work, "data-length-delimited-ms-1024000.cu8"))
        for (profile in listOf("private-valid-", "private-length-delimited-")) {
            incompleteEof(File(work, "data-${profile}ms-1024000.cu8"))
            worker(File(work, "data-${profile}ms-1024000.cu8"), true)
        }
        for (kind in listOf("dsms", "hsms")) {
            val format =
                if (kind == "dsms") VoiceDataFormat.ETSI_UDP_TEXT else VoiceDataFormat.BAOFENG_H_SMS
            for (suffix in listOf("", "-private")) {
                val file = File(work, "data-$kind$suffix-ms-1024000.cu8")
                incompleteEof(file)
                worker(file, suffix.isNotEmpty(), format)
            }
            nativeBounds(File(work, "data-$kind-ms-1024000.cu8"))
        }
        println(
            "PASS: production JNI/backend/VoiceHost; 64 M/D/H header/termination/rate/form/chunk runs; Unicode/protected; >32-bit original clocks; bounded overflow; stale/cache/key/gap; EOF including length-delimited TMS; independent call journal"
        )
    }
}
