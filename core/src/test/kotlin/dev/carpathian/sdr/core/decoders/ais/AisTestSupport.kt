package dev.carpathian.sdr.core.decoders.ais

import java.io.File

internal object AisTestData {
    val root = File("src/test/resources/decoders/ais")

    fun raw(name: String) = File(root, "$name.cu8").readBytes()

    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    fun expected() =
        File(root, "expected-wire.tsv")
            .readLines()
            .map {
                val parts = it.split('\t')
                parts[0] + ":" + parts[1]
            }
            .sorted()

    fun vectors() =
        File(root, "parser-vectors.tsv").readLines().associate {
            val p = it.split('\t')
            p[0] to requireNotNull(AisMessage.fromWire(bytes(p[1])))
        }

    fun decode(
        data: ByteArray,
        rate: Int,
        chunk: Int = 16384,
        source: AisIqSource = AisIqSource("fixture", "one", rate, 162000000),
    ): List<AisEvent.Message> {
        val engine = AisIqEngine()
        val out = ArrayList<AisEvent.Message>()
        var first = 0
        while (first < data.size / 2) {
            val n = minOf(chunk, data.size / 2 - first)
            out.addAll(
                engine
                    .process(
                        data.copyOfRange(first * 2, (first + n) * 2),
                        n,
                        first.toLong(),
                        source,
                    )
                    .filterIsInstance<AisEvent.Message>()
            )
            first += n
        }
        engine.finish()
        return out
    }

    fun events() = decode(raw("dual-1024000"), 1024000)
}
