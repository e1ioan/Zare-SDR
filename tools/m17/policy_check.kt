// Exercises the same admission/state machine used by live and replay on every RF result.
package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import java.io.File
import kotlin.math.abs

internal fun checkFrames(directory: File, vectors: File) {
    val files = directory.listFiles()!!.filter { it.extension == "frames" }
    for (file in files) {
        val fields = file.nameWithoutExtension.split('-')
        val name = fields[0]
        val p = M17Protocol(fields[1].toInt())
        val events = mutableListOf<M17Event>()
        for (line in file.readLines()) {
            val (kind, good, time, _, wire) = line.split(" ")
            p.accept(
                kind.toInt(),
                good == "1",
                wire.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
                time.toLong(),
                events::add,
            )
        }
        p.finish(events::add)
        val links = events.filterIsInstance<M17Event.Link>().map { it.link }
        val voice = events.filterIsInstance<M17Event.Voice>()
        val data = events.filterIsInstance<M17Event.Data>()
        val noise = file.nameWithoutExtension.endsWith("True")
        val noContext = noise || name in listOf("missing", "conflict", "badlsf", "golay4")
        check(
            links.size ==
                when {
                    noContext -> 0
                    name == "privacy" -> 3
                    name == "metaupdate" -> 2
                    else -> 1
                }
        ) {
            "$name links=$links"
        }
        for (ctx in links) {
            val od = name == "opendmr"
            check(
                ctx.source ==
                    (if (od) "VA3BPF" else if (name == "noidentity") "@ALL" else "YO2ZAR") &&
                    ctx.destination == "@ALL" &&
                    ctx.can == (if (od) 0 else 7)
            )
            if (od || ctx.encrypted || name in listOf("nofix", "range", "noidentity"))
                check(ctx.fix == null)
            else {
                val fix = checkNotNull(ctx.fix)
                if (name == "zero" || (name == "metaupdate" && fix.latitude == 0.0)) {
                    check(
                        fix.latitude == 0.0 &&
                            fix.longitude == 0.0 &&
                            fix.altitudeM == null &&
                            fix.courseDeg == null &&
                            fix.speedKmh == null &&
                            fix.radiusM == null
                    )
                } else
                    check(
                        abs(fix.latitude - 41.15) < .00002 &&
                            abs(fix.longitude + 8.61) < .00003 &&
                            fix.altitudeM == 120.5 &&
                            fix.courseDeg == 273 &&
                            fix.speedKmh == 37.0 &&
                            fix.radiusM == 8
                    )
            }
        }
        val count =
            when {
                noContext -> 0
                name in listOf("3200", "1600", "opendmr", "metaupdate") -> 12
                name in listOf("late", "golay3") -> 7
                name == "privacy" -> 2
                name == "signed" -> 1
                else -> 0
            }
        check(voice.size == count) { "$name ${voice.size}/$count speech" }
        val packet =
            name in listOf("maximum", "nofix", "typed", "sms", "range", "zero", "noidentity") &&
                !noise
        check(data.size == if (name == "1600" && !noise) 12 else if (packet) 1 else 0) {
            "$name data=$data"
        }
        if (name == "truncated")
            check(
                events.filterIsInstance<M17Event.Rejected>().any {
                    it.reason == "Incomplete packet"
                }
            )
        if (packet) {
            val d = data.single()
            val original = File(vectors, "$name.application").readBytes()
            val prefix =
                if (name == "typed") byteArrayOf(0xc2.toByte(), 0x81.toByte())
                else byteArrayOf(original[0])
            check(d.protocolId == if (name == "typed") 129 else original[0].toInt())
            check((prefix + d.bytes).contentEquals(original))
            if (d.protocolId == 5) check(d.sms == "ZARE M17 Porto - independent SMS fixture")
        }
        if (name == "1600" && !noise)
            data.forEachIndexed { i, d ->
                check(
                    d.protocolId == null &&
                        d.bytes.contentEquals(ByteArray(8) { (8 * i + it).toByte() })
                )
            }
    }
    println(
        "PASS ${files.size} independent RF cases through Kotlin admission, callsigns, CAN, GNSS, speech count, auxiliary bytes and packet payload"
    )
}
