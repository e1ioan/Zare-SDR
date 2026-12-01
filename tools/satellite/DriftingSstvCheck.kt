package dev.carpathian.sdr.core.satellite

import dev.carpathian.sdr.core.decoders.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private fun assertEquals(expected: Any?, actual: Any?, message: String = "") =
    check(expected == actual) { "$message expected $expected, actual $actual" }

private fun assertFalse(value: Boolean, message: String = "") = check(!value) { message }

/** Explicit standalone integration check; missing fixtures fail, never silently skip. */
fun main(args: Array<String>) {
    val directory = args.single()
    require(File(directory).isDirectory) { "Supply generated drifting-SSTV output directory" }
    for (name in listOf("control.f32", "pooled-cu8.f32", "pooled-cs16.f32")) {
        val events = mutableListOf<DecoderOutput>()
        var resets = 0
        var ends = 0
        val plugin =
            object : PcmDecoder {
                override val id = "satellite-sstv-check"
                override val sampleRate = 16000

                override fun open(emit: (DecoderOutput) -> Unit): DecoderSession {
                    val real = SstvDecoder().open(emit)
                    return object : DecoderSession by real {
                        override fun reset(clock: DecoderClock, reason: String) {
                            resets++
                            real.reset(clock, reason)
                        }

                        override fun endOfInput() {
                            ends++
                            real.endOfInput()
                        }
                    }
                }
            }
        val host = DecoderHost()
        val handle = host.start(plugin, 128)
        var first = 0L
        File(directory, name).inputStream().buffered().use { input ->
            val bytes = ByteArray(4096)
            val pcm = FloatArray(1024)
            while (true) {
                var count = 0
                while (count < bytes.size) {
                    val n = input.read(bytes, count, bytes.size - count)
                    if (n < 0) break
                    count += n
                }
                if (count == 0) break
                assertEquals(0, count % 4)
                val view =
                    ByteBuffer.wrap(bytes, 0, count).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                val frames = count / 4
                view.get(pcm, 0, frames)
                val deadline = System.nanoTime() + 5_000_000_000
                while (!handle.canAcceptBlock) {
                    check(System.nanoTime() < deadline)
                    Thread.sleep(1)
                }
                check(handle.offer(pcm, frames, first, 64000))
                events += handle.drainOutputs()
                first += frames
            }
        }
        handle.finish()
        check(handle.awaitClosed(5000))
        events += handle.drainOutputs()
        check(handle.failure == null) { handle.failure.orEmpty() }
        check(handle.droppedBlocks.get() == 0L)
        assertEquals(1, resets, name)
        assertEquals(1, ends, name)
        host.close()
        val detections = events.filterIsInstance<DecoderOutput.Detected>()
        assertEquals(listOf("Robot36"), detections.map { it.mode }, name)
        val images =
            events.filterIsInstance<DecoderOutput.Image>().filter { it.kind == ImageKind.FRAME }
        println("$name detections=${detections.map { it.mode }}")
        val finalImages = images.filter { it.disposition != Disposition.PROGRESS }
        assertEquals(1, finalImages.size, name)
        val complete = finalImages.single()
        assertEquals(240, complete.frame.rows, name)
        println(
            "$name one ${complete.disposition} ${complete.frame.mode} image rows=${complete.frame.rows}; no per-correction reset/EOF"
        )
    }
}
