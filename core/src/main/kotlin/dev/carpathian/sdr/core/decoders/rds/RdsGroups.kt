package dev.carpathian.sdr.core.decoders.rds

/**
 * RDS 26-bit block synchronization and group assembly. No RF or platform dependencies. Input bits
 * must be decoded differential RDS data bits, MSB first, at 1187.5 bit/s. CRC polynomial
 * x^10+x^8+x^7+x^5+x^4+x^3+1, including the 10-bit offset word.
 */
internal object RdsCheck {
    private const val POLY = 0x5B9
    // EN 50067 Table B.1: D=0x1B4, C'=0x350. Keep independent upstream
    // vectors in RdsIndependentTest: a local encoder once repeated this swap.
    val offsets = intArrayOf(0x0FC, 0x198, 0x168, 0x1B4, 0x350) // A B C D C'

    fun remainder(value: Int): Int {
        var reg = value
        for (i in 25 downTo 10) if ((reg and (1 shl i)) != 0) reg = reg xor (POLY shl (i - 10))
        return reg and 1023
    }

    fun offset(value: Int): Int = offsets.indexOf(remainder(value))

    fun word(value: Int): Int = (value ushr 10) and 0xffff
}

internal class RdsGroupFramer(private val onGroup: (IntArray, Long) -> Unit) {
    private val blocks = IntArray(4)
    private var rolling = 0
    private var bitsSeen = 0L
    private var nextBlock = -1
    private var received = 0
    private var candidateA = 0
    private var lastValidGroupBit = 0L
    // 2.0 seconds of recovered bits without a complete group invalidates lock.
    // Does not depend on wall time or audio playback time.
    private val noGroupTimeoutBits = 2375L
    var validGroups = 0L
        private set

    var invalidBlocks = 0L
        private set

    var syncLosses = 0L
        private set

    var locked = false
        private set

    /** Scan all offsets while unlocked; require full A/B/C-or-C'/D group before publishing. */
    fun offer(bit: Int) {
        require(bit == 0 || bit == 1)
        rolling = ((rolling shl 1) or bit) and 0x3ffffff
        bitsSeen++
        if (locked && bitsSeen - lastValidGroupBit >= noGroupTimeoutBits) {
            locked = false
            syncLosses++
            nextBlock = -1
            received = 0
        }
        if (bitsSeen < 26) return
        if (nextBlock == -1) {
            if (RdsCheck.offset(rolling) == 0) {
                candidateA = RdsCheck.word(rolling)
                blocks[0] = candidateA
                nextBlock = 1
                received = 0
            }
            return
        }
        received++
        if (received < 26) return
        received = 0
        val offset = RdsCheck.offset(rolling)
        val good =
            when (nextBlock) {
                0 -> offset == 0
                1 -> offset == 1
                2 -> offset == 2 || offset == 4
                3 -> offset == 3
                else -> false
            }
        if (!good) {
            invalidBlocks++
            if (locked) syncLosses++
            locked = false
            nextBlock = -1
            // Failed expected word can also be a fresh A.
            if (offset == 0) {
                blocks[0] = RdsCheck.word(rolling)
                nextBlock = 1
            }
            return
        }
        blocks[nextBlock] = RdsCheck.word(rolling)
        if (nextBlock == 3) {
            val versionB = (blocks[1] and 0x0800) != 0
            // C' must accompany a B-version group; C must accompany an A-version group.
            // Preserve the observed C/C' offset for this group.
            if (
                (versionB && (lastCOffset != 4 || blocks[2] != blocks[0])) ||
                    (!versionB && lastCOffset != 2)
            ) {
                invalidBlocks++
                locked = false
                syncLosses++
            } else {
                validGroups++
                lastValidGroupBit = bitsSeen
                locked = true
                onGroup(blocks.copyOf(), bitsSeen)
            }
            // Retain the 26-bit stride across D -> A while locked. Scanning
            // every bit here can mistake an overlapping window for a new A
            // and discard a completely valid following group.
            nextBlock = if (locked) 0 else -1
        } else {
            if (nextBlock == 2) lastCOffset = offset
            nextBlock++
        }
    }

    private var lastCOffset = -1

    fun reset() {
        rolling = 0
        bitsSeen = 0
        nextBlock = -1
        received = 0
        locked = false
        lastCOffset = -1
        lastValidGroupBit = 0
    }
}
