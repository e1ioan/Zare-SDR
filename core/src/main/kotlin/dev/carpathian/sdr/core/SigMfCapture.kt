package dev.carpathian.sdr.core

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

interface RawIqCapture {
    fun offer(block: BorrowedIqBlock, centerHz: Long)
    fun cancel(reason: String)
    fun sourceGap(reason: String) = boundary(reason)
    fun boundary(reason: String)
}

class SigMfCapture(
    private val destination: File,
    private val format: SampleFormat,
    private val sampleRate: Int,
    private val samples: Long,
    maxComplex: Int,
    private val hardware: String,
    private val recorder: String,
    private val receiver: ReceiverSettings,
    private val initialCenterHz: Long,
    private val offsetHz: Int,
    private val capabilities: Capabilities? = null,
    private val finished: (Boolean, String) -> Unit,
) : RawIqCapture {
    private class Slot(size: Int) {
        val bytes = ByteArray(size)
        var count = 0
        var index = 0L
        var center = 0L
        var reason: String? = null
        var startedAt: Instant? = null
    }

    // Manual captures last at most 60 seconds; M17 produces one frame per 40 ms.
    // Store source positions only. The disk worker intersects them with the actual saved segments.
    private val encryptedFrames = LongArray(2048)
    private var marked = 0

    @Synchronized
    fun observeM17Encryption(sample: Long) {
        if (marked < encryptedFrames.size && terminal.get() == null) encryptedFrames[marked++] = sample
    }

    @Synchronized
    private fun classify(writer: SigMf.Writer) {
        for (i in 0 until marked) if (writer.markM17EncryptedSample(encryptedFrames[i])) break
    }

    private val free = ArrayBlockingQueue<Slot>(32).apply {
        require(maxComplex in 1..16_384)
        repeat(32) { add(Slot(maxComplex * format.bytesPerComplex)) }
    }
    private val queued = ArrayBlockingQueue<Slot>(32)
    // Null while recording. Empty means the worker owns publication; otherwise cancelled.
    private val terminal = AtomicReference<String?>(null)
    private var pendingGap: String? = null // acquisition owner only
    private var offered = 0L // acquisition owner only

    init {
        require(sampleRate > 0 && samples in 1..(sampleRate.toLong() * ReferenceIq.MAX_DURATION_SECONDS))
        thread(name = "sdr-sigmf-capture") { save() }
    }

    override fun offer(block: BorrowedIqBlock, centerHz: Long) {
        if (terminal.get() != null || offered >= samples) return
        val count = minOf(samples - offered, block.complexCount.toLong()).toInt()
        val slot = free.poll()
        if (slot == null) {
            cancel("capture writer could not keep up")
            return
        }
        slot.count = count * format.bytesPerComplex
        if (block.format != format || slot.count > slot.bytes.size) {
            free.add(slot)
            cancel("capture IQ format or size changed")
            return
        }
        block.bytes.copyInto(slot.bytes, endIndex = slot.count)
        slot.index = block.firstComplexSample
        slot.center = centerHz
        slot.reason = pendingGap ?: block.discontinuity
        slot.startedAt = if (offered == 0L) Instant.now() else null
        pendingGap = null
        offered += count
        queued.add(slot)
    }

    override fun cancel(reason: String) { terminal.compareAndSet(null, reason.ifBlank { "cancelled" }) }
    // Source indices and block markers describe acquisition boundaries on the next accepted block.
    override fun sourceGap(reason: String) { pendingGap = reason }
    override fun boundary(reason: String) = Unit

    private fun take(): Slot {
        while (true) {
            terminal.get()?.let { error(it) }
            queued.poll(50, TimeUnit.MILLISECONDS)?.let { return it }
        }
    }

    private fun save() {
        var partial: File? = null
        var success = false
        var result = "IQ capture discarded"
        try {
            check(destination.parentFile.usableSpace >= samples * format.bytesPerComplex + 16_000_000L) {
                "Not enough storage for IQ capture"
            }
            val staging = File.createTempFile(".sigmf-", ".partial", destination.parentFile)
            partial = staging
            val first = take()
            val savedOffset = if (first.center == initialCenterHz) offsetHz else 0
            staging.outputStream().buffered().use { output ->
                SigMfArchive.write(
                    output,
                    samples,
                    format,
                    sampleRate,
                    hardware,
                    recorder,
                    receiver,
                    savedOffset,
                    capabilities,
                ) { writer ->
                    var remaining = samples
                    var slot = first
                    while (true) {
                        try {
                            writer.write(
                                BorrowedIqBlock(slot.bytes, slot.count, format, slot.index, slot.reason),
                                slot.center, slot.startedAt,
                            )
                            remaining -= slot.count / format.bytesPerComplex
                        } finally {
                            free.add(slot)
                        }
                        if (remaining == 0L) break
                        slot = take()
                    }
                    classify(writer)
                }
            }
            SigMfArchive.inspect(staging)
            check(terminal.compareAndSet(null, "")) { terminal.get().orEmpty() }
            check(!destination.exists()) { "IQ destination already exists" }
            Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            success = true
            result = "SigMF IQ saved (${samples / sampleRate} s)"
        } catch (e: Exception) {
            result = "IQ capture discarded: ${e.message}"
        } finally {
            terminal.compareAndSet(null, result)
            partial?.delete()
            finished(success, result)
        }
    }
}
