import dev.carpathian.sdr.core.decoders.PacketClock
import dev.carpathian.sdr.core.decoders.acars.AcarsEngine
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Test-only mono little-endian float32 harness. Output: sample, parity-free block hex. */
fun main(args: Array<String>) {
    require(args.size == 2) { "AcarsHarnessKt input.f32 actualRate" }
    val rate = args[1].toInt()
    val clock = PacketClock("offline", "one", rate)
    val engine = AcarsEngine()
    val bytes = ByteArray(4096 * 4)
    var first = 0L
    val started = System.nanoTime()
    fun emit(r: dev.carpathian.sdr.core.decoders.acars.AcarsBlock) {
        val raw = r.rawBytes
        val payload = raw.copyOfRange(1,raw.size-3).joinToString("") { "%02x".format(it.toInt() and 127) }
        println("${r.observedSample}\t$payload")
    }
    FileInputStream(args[0]).use { input ->
        while (true) {
            val count = input.readNBytes(bytes, 0, bytes.size)
            if (count == 0) break
            require(count % 4 == 0) { "Truncated float32 input" }
            val buffer = ByteBuffer.wrap(bytes,0,count).order(ByteOrder.LITTLE_ENDIAN)
            val pcm = FloatArray(count/4) { buffer.float }
            engine.process(pcm, pcm.size, first, clock).forEach(::emit)
            first += pcm.size
        }
    }
    engine.finish().forEach(::emit)
    System.err.println("samples=$first duration=${first.toDouble()/rate} seconds elapsed=${(System.nanoTime()-started)/1e9} accepted=${engine.acceptedBlocks} rejectedCandidates=${engine.rejectedCandidates}")
}
