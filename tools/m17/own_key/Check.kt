package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import java.io.File

private fun String.bytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private fun speech(bits: List<ByteArray>, high: Boolean): List<Short> {
    val h = M17Speech.open(high)
    check(h != 0L)
    return try {
        bits.flatMap { b -> ShortArray(320).also { M17Speech.decode(h, b, it) }.asList() }
    } finally {
        M17Speech.close(h)
    }
}

private fun events(file: File, key: ByteArray?, profile: M17KeyProfile?): List<M17Event> {
    val rate = file.nameWithoutExtension.split("-")[2].toInt()
    val app =
        M17Protocol(rate, profile) { p, lsf, fn, b ->
            M17CryptoNative.openPayload(p.number, key!!, lsf, fn, b)
        }
    val events = mutableListOf<M17Event>()
    file.forEachLine {
        val (kind, good, sample, bytes) = it.split(" ")
        app.accept(kind.toInt(), good == "1", bytes.bytes(), sample.toLong(), events::add)
    }
    app.finish(events::add)
    return events
}

fun main(args: Array<String>) {
    checkEdges()
    val dir = File(args.single())
    val keys = mutableMapOf<Int, ByteArray>()
    val answers = File(dir, "answers.tsv").readLines()
    for (row in answers) {
        val fields = row.split('\t')
        val p = fields[0].toInt()
        val key = fields[1].bytes()
        val lsf = fields[2].bytes()
        val fn = fields[3].toInt(16)
        val cipher = fields[5].bytes()
        check(
            M17Link.parse(lsf)?.let {
                M17KeyProfile.fromType(it.type)?.number == p && it.fix == null
            } == true
        )
        keys[p] = key
        check(M17CryptoNative.openPayload(p, key, lsf, fn, cipher))
        check(cipher.contentEquals(fields[4].bytes()))
    }
    println("PASS ${answers.size} independent raw LSF/payload KATs")
    var runs = 0
    dir.listFiles()!!
        .filter { it.name.startsWith("rx-") }
        .forEach { file ->
            val number = file.name.split("-")[1].toInt()
            val profile = M17KeyProfile.entries.single { it.number == number }
            val reference =
                File(dir, "p$number.txt").readLines().map { it.substringAfter(' ').bytes() }
            val result = events(file, keys.getValue(number), profile)
            val links = result.filterIsInstance<M17Event.Link>().map { it.link }
            check(
                links.map { it.dataType } == listOf(2, 3, 1) &&
                    links.all {
                        it.keyApplied &&
                            it.encrypted &&
                            it.fix == null &&
                            it.can == 7 &&
                            it.source == "YO2ZAR" &&
                            it.destination == "@ALL"
                    }
            ) {
                file.name
            }
            check(result.none { it is M17Event.Rejected })
            for (high in listOf(true, false)) {
                val wanted =
                    if (high) reference.take(4)
                    else reference.subList(4, 8).map { it.copyOfRange(0, 8) }
                val got =
                    result
                        .filterIsInstance<M17Event.Voice>()
                        .filter { it.mode3200 == high }
                        .map { it.bits }
                check(
                    got.size == wanted.size && got.indices.all { got[it].contentEquals(wanted[it]) }
                ) {
                    file.name
                }
                check(speech(got, high) == speech(wanted, high)) { "PCM mismatch " + file.name }
            }
            val data = result.filterIsInstance<M17Event.Data>().map { it.bytes }
            val want = reference.subList(4, 8).map { it.copyOfRange(8, 16) } + reference.takeLast(4)
            check(data.size == want.size && data.indices.all { data[it].contentEquals(want[it]) })
            if (file.name.endsWith("-250000-cu8.txt")) {
                for (missing in listOf(null, M17KeyProfile.entries[number % 6])) {
                    val blocked = events(file, keys.getValue(number), missing)
                    check(blocked.none { it is M17Event.Voice || it is M17Event.Data })
                    check(
                        blocked.filterIsInstance<M17Event.Link>().all {
                            it.link.encrypted && !it.link.keyApplied
                        }
                    )
                }
                val wrong =
                    keys.getValue(number).copyOf().also {
                        it[it.lastIndex] = (it.last().toInt() xor 1).toByte()
                    }
                val admitted = events(file, wrong, profile)
                check(admitted.filterIsInstance<M17Event.Link>().all { it.link.keyApplied })
                check(
                    !admitted
                        .filterIsInstance<M17Event.Voice>()
                        .first()
                        .bits
                        .contentEquals(reference.first())
                )
            }
            runs++
        }
    check(runs == 216)
    println(
        "PASS $runs pooled profile/rate/encoding combinations, 648 streams; exact speech, PCM, auxiliary and raw data"
    )
}
