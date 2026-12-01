package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.decoders.voice.*
import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.ArrayDeque
import java.util.UUID
import java.time.Instant

/** Single-worker recorder. All disk operations and event consumption stay off acquisition. */
class DmrAutoCapture(
    private val directory: File,
    private val maxClipSeconds: Int = 60,
    private val canPublish: () -> Boolean = { true },
    private val notify: (String) -> Unit,
) {
    init { require(maxClipSeconds in 1..60) }

    companion object {
        const val STORAGE_BUDGET_BYTES = 1_073_741_824L
        const val FREE_SPACE_RESERVE_BYTES = 64_000_000L
        const val MAX_COMPLEX_PER_BLOCK = 16_384

        fun clipSamples(rate: Int, format: SampleFormat, usedBytes: Long, freeBytes: Long, seconds: Int = 60): Long {
            require(rate > 0 && usedBytes >= 0 && freeBytes >= 0 && seconds in 1..60)
            val available = minOf(
                (STORAGE_BUDGET_BYTES - usedBytes).coerceAtLeast(0),
                (freeBytes - FREE_SPACE_RESERVE_BYTES).coerceAtLeast(0),
            )
            val dataBytes = (available - SigMfArchive.MAX_OVERHEAD_BYTES).coerceAtLeast(0)
            return minOf(seconds.toLong() * rate, dataBytes / format.bytesPerComplex)
        }
    }

    data class Input(
        val source: VoiceSource,
        val config: RadioConfig,
        val receiver: ReceiverSettings,
        val first: Long,
        val bytes: ByteArray,
        val count: Int,
        val utc: Long,
        val format: SampleFormat = SampleFormat.CU8,
        val discontinuity: String? = null,
        val hardware: String? = null,
    )

    private val ring = ArrayDeque<Input>()
    private var input: Input? = null
    private var expected: Long? = null
    private var mode = 0
    private var resumeActiveCalls = false
    private var lost = 0L
    private val active = mutableSetOf<Triple<Int, Long, Long>>()
    private var tail: Long? = null
    private var file: RandomAccessFile? = null
    private var partial: File? = null
    private var destination: File? = null
    private var writer: SigMfArchive.StreamingWriter? = null
    private var clipLimit = 0L
    var retainedBytes = 0L
        private set
    private var written = 0L
    private var start = 0L
    private var next = 0L
    var recording = false
        private set

    /** Startup only, on the disk worker; finalized recordings are never removed. */
    fun discardInterrupted() {
        check(file == null)
        directory
            .listFiles()
            ?.filter {
                it.name.startsWith("DMR-auto-") &&
                    (it.name.endsWith(".asdriq.partial") || it.name.endsWith(".sigmf.partial")) &&
                    it.isFile &&
                    !Files.isSymbolicLink(it.toPath())
            }
            ?.forEach { check(it.delete()) { "Cannot remove interrupted recording" } }
    }

    fun setMode(value: Int) {
        require(value in 0..2)
        if (value != mode) {
            finish()
            reset()
            mode = value
            resumeActiveCalls = value != 0
            notify(if (value == 0) "Off" else "Armed")
        }
    }

    private fun reset() {
        ring.clear()
        retainedBytes = 0
        input = null
        expected = null
        active.clear()
        tail = null
        resumeActiveCalls = false
    }

    fun boundary(reason: String, discard: Boolean = false) {
        if (discard) abort() else finish()
        reset()
        notify(reason)
    }

    fun stop() {
        boundary("Stopped")
    }

    fun ingest(b: Input, events: VoiceCallEventBatch) {
        val width = b.format.bytesPerComplex
        require(b.format == SampleFormat.CU8 || b.format == SampleFormat.CS16_LE)
        require(b.count in width..minOf(b.bytes.size, MAX_COMPLEX_PER_BLOCK * width) && b.count % width == 0)
        require(b.first >= 0 && b.first <= Long.MAX_VALUE - b.count / width)
        require(b.source.clock.sampleRate == b.config.sampleRate && b.source.clock.hardwareCenterHz == b.config.frequencyHz)
        if (mode == 0) return
        try {
            val old = input
            if (
                old != null &&
                    (old.source != b.source || old.config != b.config || old.receiver != b.receiver || old.format != b.format)
            )
                boundary("Source changed")
            if (b.discontinuity != null || (expected != null && expected != b.first))
                boundary("IQ gap; partial recording discarded", true)
            input = b
            expected = b.first + b.count / width
            retain(b)
            val keep = b.first + b.count / width - 2L * b.config.sampleRate
            while (ring.size > 1 && ring.first.first + ring.first.count / width <= keep)
                retainedBytes -= ring.removeFirst().bytes.size
            accept(events)
            flush()
        } catch (error: Exception) {
            abort()
            reset()
            mode = 0
            notify("Auto IQ stopped: ${error.message ?: "storage or recording error"}")
        }
    }

    /** Coalesce tiny source blocks so pre-roll bounds include array and entry overhead. */
    private fun retain(b: Input) {
        val width = b.format.bytesPerComplex
        val capacity = MAX_COMPLEX_PER_BLOCK * width
        var offset = 0
        while (offset < b.count) {
            val last = ring.peekLast()
            if (last != null && last.count < capacity) {
                val size = minOf(capacity - last.count, b.count - offset)
                b.bytes.copyInto(last.bytes, last.count, offset, offset + size)
                ring.removeLast()
                ring.addLast(last.copy(count = last.count + size))
                offset += size
            } else {
                val bytes = ByteArray(capacity)
                val size = minOf(capacity, b.count - offset)
                b.bytes.copyInto(bytes, 0, offset, offset + size)
                val first = b.first + offset / width
                val utc = b.source.clock.utcMillis(first)
                    ?: b.utc + (first - b.first) * 1000 / b.config.sampleRate
                ring.addLast(b.copy(first = first, bytes = bytes, count = size, utc = utc))
                retainedBytes += capacity
                offset += size
            }
        }
    }

    /** Also called during idle/stop so terminal events do not require another IQ block. */
    fun events(batch: VoiceCallEventBatch) {
        if (mode == 0) {
            lost = batch.lostEvents
            return
        }
        try {
            accept(batch)
            flush()
        } catch (error: Exception) {
            abort()
            reset()
            mode = 0
            notify("Auto IQ stopped: ${error.message ?: "recording error"}")
        }
    }

    private fun eligible(c: VoiceCall) = mode == 2 || c.privacy == VoicePrivacy.CLEAR

    private fun accept(batch: VoiceCallEventBatch) {
        if (batch.lostEvents != lost) {
            lost = batch.lostEvents
            abort()
            reset()
            mode = 0
            notify("Auto IQ stopped: call-event loss")
            return
        }
        val b = input ?: return
        val events = if (resumeActiveCalls && ring.isNotEmpty() && batch.active.any { it.source == b.source }) {
            resumeActiveCalls = false
            batch.active.filter { it.source == b.source }.map {
                it.copy(kind = VoiceCallEventKind.START,
                    sample = maxOf(it.sample, ring.first.first))
            } + batch.events
        } else batch.events
        for (e in events) {
            if (e.source != b.source) continue
            if (e.sample < (ring.peekFirst()?.first ?: b.first)) continue
            if (e.kind != VoiceCallEventKind.END) resumeActiveCalls = false
            val id = Triple(e.call.slot, e.call.revision, e.call.activityId)
            if (e.kind == VoiceCallEventKind.END) {
                if (e.reason in listOf(VoiceCallEventReason.INPUT_GAP, VoiceCallEventReason.INPUT_OVERFLOW, VoiceCallEventReason.FAILURE)) {
                    boundary("Decoder input lost; partial recording discarded", true)
                    return
                }
                if (!active.remove(id)) continue
                if (
                    e.reason !in
                        listOf(
                            VoiceCallEventReason.TERMINATOR,
                            VoiceCallEventReason.TIMEOUT,
                            VoiceCallEventReason.REPLACED,
                        )
                ) {
                    finish()
                    active.clear()
                    tail = null
                    ring.clear()
                    retainedBytes = 0
                } else if (active.isEmpty()) tail = Math.addExact(e.sample, 3L * b.config.sampleRate)
            } else if (eligible(e.call)) {
                active.add(id)
                tail = null
                if (file == null && ring.isNotEmpty())
                    open(maxOf(ring.first.first, e.sample - 2L * b.config.sampleRate))
            } else {
                active.remove(id)
                if (active.isEmpty() && file != null) tail = Math.addExact(e.sample, 3L * b.config.sampleRate)
            }
        }
    }

    private fun open(first: Long) {
        val b = input ?: return
        check(directory.isDirectory || directory.mkdirs())
        val used = directory.listFiles()?.filter { it.name.startsWith("DMR-auto-") }
            ?.fold(0L) { total, file -> Math.addExact(total, file.length()) } ?: 0L
        clipLimit = minOf(
            clipSamples(b.config.sampleRate, b.format, used, directory.usableSpace, maxClipSeconds),
            Long.MAX_VALUE - first,
        )
        check(clipLimit > 0) { "byte budget exhausted or insufficient free space" }
        destination = File(
            directory,
            "DMR-auto-${b.source.channelHz}-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}.sigmf",
        )
        partial = File(directory, destination!!.name + ".partial")
        file = RandomAccessFile(partial, "rw")
        writer = SigMfArchive.StreamingWriter(
            file!!, b.format, b.config.sampleRate, b.hardware, "Zare DMR auto",
            b.receiver, (b.source.channelHz - b.config.frequencyHz).toInt(),
            b.source.clock.sourceId, b.source.clock.segmentId,
        )
        start = first
        next = first
        written = 0
        recording = true
        val seconds = clipLimit.toDouble() / b.config.sampleRate
        notify("Recording DMR IQ · ${"%.3f".format(java.util.Locale.ROOT, seconds)} s clip limit")
    }

    private fun flush() {
        if (file == null && active.isNotEmpty() && ring.isNotEmpty()) open(ring.first.first)
        if (file == null) return
        val b = input ?: return
        for (p in ring) {
            var from = maxOf(next, p.first)
            val end = p.first + p.count / p.format.bytesPerComplex
            while (from < end && file != null) {
                val limit = minOf(start + clipLimit, tail ?: Long.MAX_VALUE)
                val to = minOf(end, limit)
                if (to > from) {
                    check(from == next) { "IQ gap" }
                    val offset = ((from - p.first) * p.format.bytesPerComplex).toInt()
                    val size = ((to - from) * p.format.bytesPerComplex).toInt()
                    val bytes = if (offset == 0 && size == p.bytes.size) p.bytes
                        else p.bytes.copyOfRange(offset, offset + size)
                    val utc = p.source.clock.utcMillis(from)
                        ?: p.utc + (from - p.first) * 1000 / p.config.sampleRate
                    writer!!.write(
                        BorrowedIqBlock(bytes, size, p.format, from), p.config.frequencyHz,
                        if (written == 0L) Instant.ofEpochMilli(utc) else null,
                    )
                    written += to - from
                    next = to
                    from = to
                }
                if (next >= limit) {
                    val continueAt = next
                    val keep = active.isNotEmpty() || (tail != null && tail!! > next)
                    finish()
                    if (keep && from < end) open(continueAt) else break
                } else break
            }
        }
        if (file == null && active.isNotEmpty() && expected != null) open(expected!!)
    }

    private fun finish() {
        val out = file ?: return
        try {
            if (written > 0) {
                writer!!.finish()
                out.fd.sync()
                out.close()
                file = null
                SigMfArchive.inspect(partial!!)
                if (!canPublish()) {
                    check(partial!!.delete()) { "Cannot discard invalidated recording" }
                    return
                }
                check(!destination!!.exists()) { "Auto IQ destination exists" }
                Files.move(
                    partial!!.toPath(),
                    destination!!.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                )
                notify("Saved ${destination!!.name}")
            } else {
                out.close()
                file = null
                partial?.delete()
            }
        } catch (e: Exception) {
            runCatching { out.close() }
            partial?.delete()
            throw e
        } finally {
            file = null
            writer = null
            recording = false
        }
    }

    private fun abort() {
        runCatching { file?.close() }
        file = null
        writer = null
        partial?.delete()
        recording = false
    }
}
