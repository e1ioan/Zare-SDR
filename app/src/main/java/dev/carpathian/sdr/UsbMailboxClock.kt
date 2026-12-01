package dev.carpathian.sdr

import dev.carpathian.sdr.core.*

/** Software callback clock only; a queue eviction must never look contiguous. */
internal class UsbMailboxClock {
    private var next = 0L
    var missingComplex = 0L
        private set

    fun block(bytes: ByteArray, count: Int, first: Long): BorrowedIqBlock {
        require(first >= next) { "USB callback clock moved backwards" }
        val missing = first - next
        val gap = if (missing > 0) "USB software mailbox dropped $missing complex samples" else null
        val block = BorrowedIqBlock(bytes, count, SampleFormat.CU8, first, gap)
        missingComplex += missing
        next = first + block.complexCount
        return block
    }
}

internal data class UsbMailboxStats(
    val callbacks: Long = 0,
    val popped: Long = 0,
    val dropped: Long = 0,
    val peak: Long = 0,
    val depth: Long = 0,
    val readGapNanos: Long = 0,
    val lockWaitNanos: Long = 0,
    val callbackGapNanos: Long = 0,
    val droppedComplex: Long = 0,
    val minBytes: Long = 0,
    val maxBytes: Long = 0,
    val emptyCallbacks: Long = 0,
) {
    companion object {
        fun from(values: LongArray): UsbMailboxStats {
            require(values.size == 14 || values.size == 15)
            return UsbMailboxStats(
                values[1],
                values[2],
                values[3],
                values[4],
                values[5],
                values[6],
                values[7],
                values[8],
                values[9],
                values[10],
                values[11],
                values[12],
            )
        }
    }

    fun text() =
        "Built-in USB mailbox dataCallbacks=$callbacks popped=$popped droppedBlocks=$dropped droppedComplex=$droppedComplex; callback bytes min/max=$minBytes/$maxBytes empty=$emptyCallbacks; depth=$depth/8 peak=$peak/8; read-call spacing max=%.3fms data-callback spacing max=%.3fms callback queue-lock wait max=%.3fms. Software loss only; hardware loss UNKNOWN."
            .format(
                java.util.Locale.US,
                readGapNanos / 1e6,
                callbackGapNanos / 1e6,
                lockWaitNanos / 1e6,
            )
}
