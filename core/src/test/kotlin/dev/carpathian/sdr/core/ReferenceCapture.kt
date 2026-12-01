package dev.carpathian.sdr.core

import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Disk writing never blocks acquisition. Any queue overflow invalidates the
 * entire clip; an incomplete file never replaces the last complete reference. */
class ReferenceCapture(private val destination: File, private val info: IqMetadata,
                       private val finished: (Boolean, String) -> Unit) : RawIqCapture {
    private val queue=IqQueue(32)
    private val cancellation=AtomicReference<String?>(null)
    private val done=AtomicBoolean(false)
    init {
        thread(name="sdr-iq-capture") {
            val partial=File(destination.parentFile,"${destination.name}.${System.nanoTime()}.partial")
            var success=false;var result="Capture cancelled"
            try {
                val requiredBytes = info.headerBytes + info.samples * 2
                check(destination.parentFile.usableSpace >= requiredBytes + 16_000_000L) {
                    "Not enough storage for IQ capture"
                }
                DataOutputStream(partial.outputStream().buffered()).use { output ->
                    ReferenceIq.writeHeader(output,info)
                    var remaining=info.samples*2
                    while(remaining>0) {
                        cancellation.get()?.let { error(it) }
                        val block=queue.take() ?: continue
                        try {
                            val count=minOf(remaining,block.count.toLong()).toInt()
                            output.write(block.bytes,0,count);remaining-=count
                        } finally { queue.release(block) }
                    }
                }
                cancellation.get()?.let { error(it) }
                ReferenceIq.inspect(partial)
                Files.move(partial.toPath(),destination.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
                success=true;result="IQ saved (${info.samples / info.config.sampleRate} s)"
            } catch(e: Exception) { result="IQ capture discarded: ${e.message}" }
            finally { done.set(true);partial.delete();finished(success,result) }
        }
    }
    fun offer(bytes: ByteArray,count: Int) {
        if(done.get() || cancellation.get()!=null) return
        if(!queue.offer(bytes,count)) cancel("capture writer could not keep up; no partial clip saved")
    }
    override fun offer(block: BorrowedIqBlock, centerHz: Long) = offer(block.bytes, block.byteCount)
    override fun boundary(reason: String) = cancel(reason)
    override fun cancel(reason: String) { cancellation.compareAndSet(null,reason) }
}
