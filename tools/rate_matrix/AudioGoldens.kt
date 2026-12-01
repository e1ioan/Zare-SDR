import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.aprs.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import kotlin.math.abs

fun main(args: Array<String>) {
    val pcm = File(args[1]).inputStream().buffered()
    val bytes = ByteArray(4 * 2048)
    val samples = FloatArray(2048)
    var first = 0L
    fun read(block: (Int) -> Unit) {
        pcm.use {
            while (true) {
                val len = it.readNBytes(bytes, 0, bytes.size)
                if (len == 0) break
                require(len % 4 == 0)
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val n = len / 4
                repeat(n) { i -> samples[i] = buf.float }
                block(n)
                first += n
            }
        }
    }
    if (args[0] == "APRS") {
        val modem = AprsEngine()
        val source = PacketSource("fixture", "matrix", 64000)
        read { n ->
            modem.process(samples, n, first, source).filterIsInstance<AprsEvent.Packet>().forEach {
                p ->
                val word = p.frame.copyWire().joinToString("") { "%02x".format(it.toInt() and 255) }
                println("FRAME $word ${p.observedFlagEndSample}")
            }
        }
        modem.finish()
    } else {
        var count = 0
        val expected = ImageIO.read(File(args[2]))
        val plugin = SstvDecoder(SstvMode.AUTO)
        val session =
            plugin.open { e ->
                if (e is DecoderOutput.Detected) println("DETECTED ${e.mode} tick=${e.firstTick}")
                if (
                    e is DecoderOutput.Image &&
                        e.kind == ImageKind.FRAME &&
                        e.disposition != Disposition.PROGRESS
                )
                    println(
                        "IMAGE ${e.disposition} rows=${e.frame.rows} end=${e.lastTick} reason=${e.reason}"
                    )
                if (
                    e is DecoderOutput.Image &&
                        e.kind == ImageKind.FRAME &&
                        e.disposition == Disposition.COMPLETE
                ) {
                    check(e.frame.mode == "PD50" && e.frame.rows == 256)
                    var worst = 0
                    for (y in listOf(0, 1, 16, 48, 80, 112, 144, 176, 208, 240, 254, 255)) for (x in
                        20..300 step 40) for (shift in listOf(0, 8, 16)) worst =
                        maxOf(
                            worst,
                            abs(
                                (e.frame.pixel(x, y) ushr shift and 255) -
                                    (expected.getRGB(x, y) ushr shift and 255)
                            ),
                        )
                    check(worst <= 30) { "Independent PD50 colour error $worst" }
                    println("FRAME PD50-256 ${e.lastTick}")
                    ++count
                }
            }
        session.use {
            it.reset(DecoderClock(64000, plugin.sampleRate, 0), "matrix")
            val converter = PcmRateConverter(64000, plugin.sampleRate, 0, it::process)
            read { n -> converter.process(samples, n, first) }
            converter.finish()
            it.endOfInput()
        }
        check(count == 1)
    }
}
