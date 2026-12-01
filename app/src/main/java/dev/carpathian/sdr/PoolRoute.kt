package dev.carpathian.sdr

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

/** One serialized reader/control owner per consumer. The producer only writes to the pool. */
internal class PoolRoute<S : Any>(
    private val name: String,
    private val selection: () -> S?,
    private val attach: (S) -> Reader,
    private val currentInput: (generation: Int, centerHz: Long) -> Boolean,
    private val onError: (String) -> Unit,
) {
    data class Fence(val generation: Int, val through: Long)
    data class Stamp(
        val epoch: Long,
        val generation: Int,
        val center: Long,
        val revision: Long = 0,
        val first: Long? = null,
        val through: Long? = null,
    ) {
        fun sameEpoch(other: Stamp) =
            epoch == other.epoch && generation == other.generation && center == other.center &&
                revision == other.revision

        fun follows(prior: Stamp) =
            sameEpoch(prior) && (prior.through == null || first == prior.through)
    }

    interface Reader {
        val waitSignal: Long get() = 0
        /** Copy one batch into reader-owned storage. Null means empty, even at EOF. */
        fun read(): Stamp?
        fun current(epoch: Long): Boolean
        fun epoch(): Long? = null
        fun reached(fence: Fence): Boolean
        fun deliver(stamp: Stamp, current: () -> Boolean)
        fun gap() {}
        fun finish(current: (() -> Boolean)?): Boolean = true
        fun snapshot(active: Boolean) {}
        fun retire() {}
        fun detach(): Boolean = true
        fun release() {}
    }

    private class Binding<S>(val selection: S, val reader: Reader) {
        var stamp: Stamp? = null
        var detached = false
        var snapshotAt = 0L
        // A delivery gate may outlive the reader (DMR audio/data). Serialize only the
        // native currency check with handle retirement. A sealed EOF has no native handle.
        val gate = Any()
        var released = false
        var sealed: Stamp? = null
    }

    private data class End(val fence: Fence?, val deadline: Long)

    private val stopped = AtomicBoolean()
    private val ready = CountDownLatch(1)
    private val closed = CountDownLatch(1)
    @Volatile private var owner: Thread? = null
    @Volatile private var end: End? = null
    private var binding: Binding<S>? = null
    private var completed = false
    // Control can wake the published native signal. The owner clears it under
    // this lock before releasing the handle. The wait itself holds no lock.
    private val signalLock = Any()
    private var nativeSignal = 0L
    @Volatile private var startedAt = 0L
    @Volatile private var waits = 0L
    @Volatile private var wakes = 0L
    @Volatile private var timeouts = 0L

    @Volatile private var started = false

    fun start(schedule: ((() -> Unit) -> Unit)? = null) {
        check(!started)
        started = true
        val run = {
            owner = Thread.currentThread()
            startedAt = System.nanoTime()
            try {
                while (!isClosed) {
                    val signal = nativeSignal
                    val sequence = outputSequence()
                    if (poll() || isClosed || signal != nativeSignal) continue
                    if (!awaitOutput(sequence, 100))
                        LockSupport.parkNanos(
                            java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                                if (binding == null) 100 else 2
                            )
                        )
                }
            } finally {
                closeOnOwner()
            }
        }
        try {
            if (schedule == null) thread(name = "zare-$name-pool", isDaemon = true) { run() }
            else schedule(run)
        } catch (error: Throwable) {
            closeOnOwner()
            throw error
        }
    }

    /** VFO polls on its existing audio owner so the service output has a single writer. */
    fun startOnOwner() {
        check(!started)
        started = true
        owner = Thread.currentThread()
    }

    fun awaitReady(): Boolean = ready.await(2, TimeUnit.SECONDS)

    fun requestEnd(fence: Fence?) {
        end = End(fence, System.nanoTime() + 2_000_000_000L)
        signalControl()
    }

    fun finish(fence: Fence?): Boolean {
        requestEnd(fence)
        if (!closed.await(3, TimeUnit.SECONDS)) {
            stop()
            onError("$name pool EOF worker timed out")
            return false
        }
        return completed
    }

    fun stop() {
        stopped.set(true)
        signalControl()
    }

    fun signalControl() {
        synchronized(signalLock) {
            if (nativeSignal != 0L) PoolOutputWait.wake(nativeSignal)
            else LockSupport.unpark(owner)
        }
    }

    /** Sample before checking output, including any sibling output ring. */
    fun outputSequence(): Long? {
        val signal = nativeSignal
        return if (signal == 0L) null else PoolOutputWait.sequence(signal)
    }

    /** Owner only. Returns false when the binding has no native wait handle. */
    fun awaitOutput(sequence: Long?, timeoutMs: Int): Boolean {
        val signal = nativeSignal
        if (signal == 0L || sequence == null) return false
        ++waits
        when (PoolOutputWait.waitForChange(signal, sequence, timeoutMs)) {
            0 -> ++timeouts
            1 -> ++wakes
        }
        return true
    }

    fun waitSummary(): String {
        val start = startedAt
        val elapsed = if (start == 0L) 0.0 else (System.nanoTime() - start) / 1e9
        val rate = if (elapsed <= 0) 0.0 else wakes / elapsed
        return "outputWaits=$waits outputWakes=$wakes outputTimeouts=$timeouts " +
            "outputWakes/s=${"%.1f".format(java.util.Locale.US, rate)}"
    }

    val isClosed: Boolean get() = closed.count == 0L

    fun awaitClosed() {
        if (started) closed.await()
    }

    fun accepts(requested: S) = !stopped.get() && selection() == requested

    private fun valid(active: Binding<S>) =
        accepts(active.selection)

    private fun current(active: Binding<S>, stamp: Stamp): Boolean {
        if (!valid(active)) return false
        return synchronized(active.gate) {
            active.sealed?.let(stamp::sameEpoch) == true ||
                (!active.released && currentInput(stamp.generation, stamp.center) &&
                    active.reader.current(stamp.epoch))
        }
    }

    private fun checkGap(active: Binding<S>) {
        val stamp = active.stamp ?: return
        val epoch = active.reader.epoch() ?: return
        if (epoch != stamp.epoch) {
            active.stamp = null
            active.reader.gap()
        }
    }

    private fun drain(active: Binding<S>): Boolean {
        checkGap(active)
        val stamp = active.reader.read() ?: return false
        if (current(active, stamp)) {
            if (active.stamp?.let { !stamp.follows(it) } == true) active.reader.gap()
            active.stamp = stamp
            active.reader.deliver(stamp) { current(active, stamp) }
        }
        return true
    }

    private fun finishTail(active: Binding<S>, fence: Fence?): Boolean {
        if (!active.detached) {
            check(active.reader.detach()) { "$name pool EOF detach timed out" }
            active.detached = true
        }
        if (valid(active) && drain(active)) return true
        if (valid(active)) {
            val stamp = active.stamp
            val tail =
                if (stamp != null && (fence == null || stamp.generation == fence.generation) &&
                    current(active, stamp)
                ) {
                    { current(active, stamp) }
                } else null
            completed = active.reader.finish(tail)
            if (completed && tail?.invoke() == true) {
                synchronized(active.gate) { active.sealed = stamp }
            }
        }
        closeOnOwner()
        return false
    }

    private fun retire(active: Binding<S>) {
        synchronized(signalLock) { nativeSignal = 0 }
        val reader = active.reader
        try {
            synchronized(active.gate) {
                active.released = true
                reader.retire()
            }
            reader.snapshot(false)
        } finally {
            try {
                if (!active.detached && !reader.detach()) onError("$name pool detach timed out")
            } finally {
                reader.release()
            }
        }
    }

    /** Poll once, including selection changes and progress while the output ring is empty. */
    fun poll(): Boolean {
        if (isClosed) return false
        try {
            if (stopped.get()) {
                closeOnOwner()
                return false
            }
            val requested = selection()
            if (requested != binding?.selection) {
                val old = binding
                binding = null
                if (old != null) retire(old)
                if (requested != null && end == null && !stopped.get()) {
                    val reader = attach(requested)
                    binding = Binding(requested, reader)
                    synchronized(signalLock) { nativeSignal = reader.waitSignal }
                }
            }
            ready.countDown()
            val active = binding
            val terminal = end
            if (active == null) {
                if (terminal != null) closeOnOwner()
                return false
            }
            if (terminal != null) {
                val fence = terminal.fence
                if (active.detached || fence == null || active.reader.reached(fence))
                    return finishTail(active, fence)
                check(System.nanoTime() < terminal.deadline) { "$name pool EOF fence timed out" }
            }
            val now = System.nanoTime()
            if (active.snapshotAt == 0L || now - active.snapshotAt >= 1_000_000_000L) {
                active.reader.snapshot(true)
                active.snapshotAt = now
            }
            return drain(active)
        } catch (error: Exception) {
            onError(error.message ?: "$name pool worker failed")
            closeOnOwner()
            return false
        }
    }

    fun closeOnOwner() {
        if (isClosed) return
        try {
            val old = binding
            binding = null
            if (old != null) retire(old)
        } catch (error: Exception) {
            onError(error.message ?: "$name pool retirement failed")
        } finally {
            ready.countDown()
            closed.countDown()
        }
    }
}

internal object PoolOutputWait {
    init { System.loadLibrary("sdr_dsp") }

    external fun sequence(handle: Long): Long
    external fun waitForChange(handle: Long, sequence: Long, timeoutMs: Int): Int
    external fun wake(handle: Long)
}
