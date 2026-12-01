package dev.carpathian.sdr.core.decoders

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * One serialized producer per Handle. offer/reset/finish must share the source's ordering, off UI.
 * They never execute plugin code or wait for queue capacity. Poll outputs off acquisition. Each
 * handle owns independent queues/worker/mailbox. close is cooperative and nonjoining; awaitClosed
 * is for control/test threads only. A hung JVM/native plugin is quarantined, never force-killed; it
 * retains a slot.
 */
class DecoderHost(private val maxSessions: Int = 4) : AutoCloseable {
    private val slots = Semaphore(maxSessions)
    private val handles = mutableListOf<Handle>()
    private var closed = false

    init {
        require(maxSessions in 1..8)
    }

    @Synchronized
    fun start(plugin: PcmDecoder, queueBlocks: Int = 32): Handle {
        check(!closed)
        require(plugin.apiVersion == 2 && plugin.sampleRate in 8000..96000)
        require(queueBlocks in 2..128)
        check(slots.tryAcquire()) { "Decoder limit reached (includes quarantined workers)" }
        return Handle(plugin, queueBlocks) { slots.release() }
            .also {
                handles.removeAll { it.terminated }
                handles.add(it)
            }
    }

    @Synchronized
    override fun close() {
        closed = true
        handles.forEach { it.close() }
    }

    inner class Handle
    internal constructor(private val plugin: PcmDecoder, capacity: Int, done: () -> Unit) :
        AutoCloseable {
        private val work = if (plugin.id == "sstv") PcmWork.sstv else PcmWork.Counter()

        private inner class Block {
            val pcm = FloatArray(2048)
            var count = 0
            var first = 0L
            var rate = 0
            var epoch = 0L
            var reason = ""
            var gap = false
        }

        private val free = ArrayBlockingQueue<Block>(capacity + 2)
        private val queue = ArrayBlockingQueue<Block>(capacity)
        private val active = AtomicBoolean(true)
        private val epoch = AtomicLong(0)
        private val mailbox = ArrayDeque<DecoderOutput>()
        private var latestScope: DecoderOutput.Image? = null
        private var latestImage: DecoderOutput.Image? = null
        private val terminalImages = ArrayDeque<DecoderOutput.Image>()
        val evictedTerminalImages = AtomicLong(0)
        private var latestProgress: DecoderOutput.Status? = null
        private var expected = -1L
        private var lastRate = 0
        private var pendingReason = "Start"
        private var pendingGap = true
        @Volatile private var finishing = false
        @Volatile
        var terminated = false
            private set

        @Volatile
        var failure: String? = null
            private set

        val droppedBlocks = AtomicLong(0)
        private var emittingEpoch = 0L

        private fun emit(value: DecoderOutput) {
            if (!active.get() || emittingEpoch != epoch.get()) return
            synchronized(mailbox) {
                if (!active.get() || emittingEpoch != epoch.get()) return
                when (value) {
                    is DecoderOutput.Image ->
                        if (value.kind == ImageKind.RECOVERY_SCOPE) latestScope = value
                        else if (value.disposition == Disposition.PROGRESS) latestImage = value
                        else {
                            latestImage = null
                            if (terminalImages.size == 2) {
                                terminalImages.removeFirst()
                                evictedTerminalImages.incrementAndGet()
                            }
                            terminalImages.addLast(value)
                        }
                    is DecoderOutput.Status ->
                        if (value.progress != null) latestProgress = value
                        else {
                            if (mailbox.size == 16) mailbox.removeFirst()
                            mailbox.addLast(value.copy(message = value.message.take(500)))
                        }
                    else -> {
                        if (mailbox.size == 16) mailbox.removeFirst()
                        mailbox.addLast(value)
                    }
                }
            }
        }

        /**
         * Latest full frame and progress are coalesced, other events oldest-evicted at 16. Up to
         * two terminal images survive later progress; evictions have an explicit counter.
         */
        fun drainOutputs(): List<DecoderOutput> =
            synchronized(mailbox) {
                buildList {
                        latestScope?.let { add(it) }
                        addAll(mailbox)
                        addAll(terminalImages)
                        latestProgress?.let { add(it) }
                        latestImage?.let { add(it) }
                    }
                    .also {
                        mailbox.clear()
                        terminalImages.clear()
                        latestProgress = null
                        latestImage = null
                        latestScope = null
                    }
            }

        private val worker: Thread

        init {
            repeat(capacity + 2) { free.add(Block()) }
            worker =
                thread(name = "zare-decoder-${plugin.id.take(32)}", isDaemon = true) {
                    var session: DecoderSession? = null
                    try {
                        session = plugin.open(::emit)
                        var converter: PcmRateConverter? = null
                        var workerEpoch = -1L
                        while (active.get()) {
                            val b = queue.poll(20, TimeUnit.MILLISECONDS)
                            if (b == null) {
                                if (finishing) {
                                    converter?.finish()
                                    session.endOfInput()
                                    break
                                }
                                continue
                            }
                            try {
                                if (b.epoch != epoch.get()) continue
                                emittingEpoch = b.epoch
                                if (workerEpoch != b.epoch || b.gap) {
                                    session.reset(
                                        DecoderClock(b.rate, plugin.sampleRate, b.first),
                                        b.reason,
                                    )
                                    converter =
                                        PcmRateConverter(b.rate, plugin.sampleRate, b.first) {
                                            pcm,
                                            count,
                                            first ->
                                            if (active.get() && emittingEpoch == epoch.get())
                                                session.process(pcm, count, first)
                                        }
                                    workerEpoch = b.epoch
                                }
                                work.measure { converter!!.process(b.pcm, b.count, b.first) }
                            } finally {
                                free.offer(b)
                            }
                        }
                    } catch (e: Throwable) {
                        if (active.get()) {
                            failure = (e.javaClass.simpleName + ": " + e.message).take(500)
                            emit(DecoderOutput.Status("FAILED", failure!!))
                        }
                    } finally {
                        // Disable plugin emissions before close; finish/endOfInput already emitted
                        // final output.
                        active.set(false)
                        // Plugin close can also hang: bounded awaitClosed reports quarantine.
                        try {
                            session?.close()
                        } catch (e: Throwable) {
                            failure = ("Close: " + e.javaClass.simpleName).take(500)
                        }
                        active.set(false)
                        queue.clear()
                        terminated = true
                        done()
                    }
                }
        }

        /**
         * Copies borrowed samples into a preallocated block before returning. false means rejected
         * block; the next accepted block explicitly resets that plugin.
         */
        fun offer(pcm: FloatArray, count: Int, firstSample: Long, sampleRate: Int): Boolean {
            require(
                count in 1..2048 &&
                    count <= pcm.size &&
                    firstSample >= 0 &&
                    firstSample <= Long.MAX_VALUE - count
            )
            require(sampleRate in 8000..96000)
            if (!active.get() || finishing) return false
            if (firstSample != expected || lastRate != sampleRate)
                reset(
                    if (lastRate != 0 && lastRate != sampleRate) "Sample rate changed"
                    else "Source clock gap/start"
                )
            expected = firstSample + count
            lastRate = sampleRate
            val b = free.poll()
            if (b == null) {
                work.inputDrops.incrementAndGet()
                droppedBlocks.incrementAndGet()
                pendingGap = true
                pendingReason = "Queue overflow"
                return false
            }
            pcm.copyInto(b.pcm, endIndex = count)
            b.count = count
            b.first = firstSample
            b.rate = sampleRate
            b.epoch = epoch.get()
            b.reason = pendingReason
            b.gap = pendingGap
            if (queue.offer(b)) {
                pendingGap = false
                return true
            }
            free.offer(b)
            work.inputDrops.incrementAndGet()
            droppedBlocks.incrementAndGet()
            pendingGap = true
            pendingReason = "Queue overflow"
            return false
        }

        /**
         * Retune/source change/seek. Old queued work and emissions are invalidated. Reset reaches
         * plugin immediately before next accepted PCM, or close at EOF.
         */
        fun reset(reason: String) {
            pendingReason = reason.take(200)
            pendingGap = true
            epoch.incrementAndGet()
            synchronized(mailbox) {
                mailbox.clear()
                terminalImages.clear()
                latestProgress = null
                latestImage = null
                latestScope = null
            }
        }

        /**
         * Advisory for a single OFFLINE producer only. Live sources must offer once and never wait
         * for this flag. Worker only removes queue entries.
         */
        val canAcceptBlock: Boolean
            get() = active.get() && !finishing && queue.remainingCapacity() > 0

        fun finish() {
            finishing = true
        }

        override fun close() {
            if (!active.getAndSet(false)) return
            epoch.incrementAndGet()
            worker.interrupt()
            synchronized(mailbox) {
                latestImage?.let { image ->
                    if (terminalImages.size == 2) {
                        terminalImages.removeFirst()
                        evictedTerminalImages.incrementAndGet()
                    }
                    terminalImages.addLast(
                        image.copy(
                            disposition = Disposition.CANCELLED,
                            reason = "Decoder cancelled",
                        )
                    )
                }
                mailbox.clear()
                latestImage = null
                latestProgress = null
                latestScope = null
                mailbox.addLast(DecoderOutput.Status("CANCELLED", "Decoder cancelled"))
            }
        }

        val quarantined: Boolean
            get() = !active.get() && !terminated

        fun awaitClosed(timeoutMs: Long = 250): Boolean {
            require(timeoutMs in 0..5000)
            if (timeoutMs > 0) worker.join(timeoutMs)
            return terminated
        }
    }
}
