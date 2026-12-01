package dev.carpathian.sdr.core.decoders

import java.util.concurrent.atomic.AtomicLong

/** Process-lifetime counters. Only the decoder worker reads its own thread CPU clock. */
object PcmWork {
    fun interface Clock {
        fun readNs(): Long
    }

    @Volatile var clock = Clock { 0L }
    val rds = Counter()
    val acars = Counter()
    val aprs = Counter()
    val sstv = Counter()

    class Counter {
        val cpuNs = AtomicLong()
        val inputDrops = AtomicLong()

        inline fun <T> measure(action: () -> T): T {
            val start = clock.readNs()
            try {
                return action()
            } finally {
                cpuNs.addAndGet((clock.readNs() - start).coerceAtLeast(0))
            }
        }
    }
}
