package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqWorkerRuntime

/** Own thread only. Normal priority, not urgent audio; actual nice is recorded. */
internal object AndroidIqRuntime : IqWorkerRuntime {
    override fun onThreadStart() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT)
    }

    override fun cpuNanos(): Long? = android.os.Debug.threadCpuTimeNanos().takeIf { it >= 0 }

    override fun nativePriority() = android.os.Process.getThreadPriority(android.os.Process.myTid())
}
