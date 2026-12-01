import dev.carpathian.sdr.core.decoders.aprs.AprsEngine
import dev.carpathian.sdr.core.decoders.aprs.AprsEvent
import dev.carpathian.sdr.core.decoders.aprs.PacketSource
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private data class Frame(val wire: String, val flagEnd: Long, val utc: Long?)

private fun decode(file: File): List<Frame> {
    val bytes = file.readBytes()
    require(bytes.size % 4 == 0)
    val pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    val frames = mutableListOf<Frame>()
    val source = PacketSource("fixture", "one", 64_000, 144_800_000, 0, 1_700_000_000_000)
    AprsEngine().use { engine ->
        val block = FloatArray(2048)
        var first = 0L
        while (pcm.hasRemaining()) {
            val count = minOf(block.size, pcm.remaining())
            pcm.get(block, 0, count)
            engine.process(block, count, first, source).filterIsInstance<AprsEvent.Packet>().forEach {
                frames += Frame(it.frame.copyWire().joinToString("") { b -> "%02x".format(b.toInt() and 255) },
                    it.observedFlagEndSample, it.receptionUtcMillis)
            }
            first += count
        }
        check(engine.finish().nextSample == first)
    }
    return frames
}

fun main(args: Array<String>) {
    val expected = File(args[0]).readLines()
    val legacy = decode(File(args[1]))
    val pooled = decode(File(args[2]))
    check(expected.size == 8 && legacy.map { it.wire } == expected)
    check(legacy == pooled)
    println("APRS rate=${args[3]} exact_frames=${pooled.size} payload_order_flag_end_utc_exact=yes")
    pooled.forEachIndexed { i, f -> println("frame=$i flag_end=${f.flagEnd} utc_ms=${f.utc} wire=${f.wire}") }
}
