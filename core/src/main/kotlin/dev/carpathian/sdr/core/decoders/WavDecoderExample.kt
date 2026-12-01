package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.WavPcmReader
import java.io.File

/**
 * Offline/control-thread example, no USB or Android. Only this finite FILE reader waits for queue
 * capacity; acquisition must never retry/wait this way. One producer makes canAcceptBlock advisory
 * sufficient; a close/failure still aborts explicitly.
 */
object WavDecoderExample {
    fun decode(file: File, consume: (DecoderOutput) -> Unit) {
        DecoderHost().use { host ->
            val handle = host.start(PdSstvDecoder(), 128)
            try {
                WavPcmReader(file).use { reader ->
                    val pcm = FloatArray(2048)
                    while (true) {
                        val first = reader.positionFrames
                        val count = reader.read(pcm)
                        if (count == 0) break
                        while (!handle.canAcceptBlock) {
                            check(!handle.terminated && handle.failure == null) {
                                "Decoder stopped: ${handle.failure}"
                            }
                            handle.drainOutputs().forEach(consume)
                            Thread.sleep(1) // OFFLINE file reader, never live acquisition
                        }
                        check(handle.offer(pcm, count, first, reader.info.sampleRate)) {
                            "Decoder closed or rejected offline block"
                        }
                        handle.drainOutputs().forEach(consume)
                    }
                }
                handle.finish()
                check(handle.awaitClosed(5000)) { "Decoder quarantined: did not finish" }
                handle.drainOutputs().forEach(consume)
                check(handle.failure == null) { handle.failure!! }
            } finally {
                handle.close()
            }
        }
    }
}
