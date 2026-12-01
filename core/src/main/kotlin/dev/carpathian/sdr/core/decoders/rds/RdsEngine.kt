package dev.carpathian.sdr.core.decoders.rds

/**
 * Locally owned adapter metadata. MPX is real mono FM discriminator output in normalized float
 * units, approximately [-1,1], NOT speaker PCM. Caller must retain sample timing.
 */
data class MpxOrigin(
    val sourceId: String,
    val segmentId: String,
    val firstSample: Long,
    val sampleRate: Int,
) {
    init {
        require(
            sourceId.isNotBlank() &&
                segmentId.isNotBlank() &&
                firstSample >= 0 &&
                sampleRate == 171000
        )
    }
}

/**
 * Protocol/bitstream engine. Radio-frequency demodulation is NOT yet included in this class. Feed
 * *differentially decoded* RDS bits after clock recovery. Designed for MPX frontend attachment. All
 * methods on one decoder worker only; callbacks must not block.
 */
class RdsBitstreamEngine(private val emit: (RdsEvent) -> Unit) : AutoCloseable {
    private val assembler = RdsStationAssembler { snapshot ->
        emit(RdsEvent.Station(snapshot, provenance()))
    }
    internal var validatedGroupAt: ((Long) -> Unit)? = null
    private val framer = RdsGroupFramer { words, _ ->
        assembler.accept(words)
        recoveredSample?.let { validatedGroupAt?.invoke(it) }
    }
    private var origin: MpxOrigin? = null
    private var lastBitIndex = 0L
    private var recoveredSample: Long? = null
    private var closed = false
    private var ended = false
    private var publishedLock = false

    private fun provenance() =
        origin!!.let {
            RdsProvenance(
                it.sourceId,
                it.segmentId,
                it.firstSample,
                it.sampleRate,
                lastBitIndex,
                recoveredSample,
            )
        }

    fun start(metadata: MpxOrigin) {
        check(!closed)
        origin = metadata
        ended = false
        framer.reset()
        assembler.reset()
        lastBitIndex = 0
        recoveredSample = null
        publishedLock = false
        status("start")
    }

    /** Bits are 0/1 in transmission order; partial blocks are retained; caller owns buffer. */
    fun bits(data: ByteArray, length: Int = data.size) {
        check(!closed && !ended && origin != null)
        require(length in 0..data.size)
        // Reject the whole malformed block before consuming any bits.
        require((0 until length).all { data[it].toInt() in 0..1 })
        for (i in 0 until length) {
            offerOne(data[i].toInt(), null)
        }
    }

    /**
     * Fully recovered bit accompanied by its original 171 kHz MPX sample position. Unlike bitIndex,
     * inputSample is a real source-clock tick (lookahead compensated).
     */
    fun bitTimed(bit: Int, inputSample: Long) {
        check(!closed && !ended && origin != null)
        require(bit in 0..1 && inputSample >= origin!!.firstSample)
        require(recoveredSample == null || inputSample > recoveredSample!!)
        offerOne(bit, inputSample)
    }

    private fun offerOne(bit: Int, mpxtick: Long?) {
        lastBitIndex++
        recoveredSample = mpxtick
        val beforeGroups = framer.validGroups
        framer.offer(bit)
        // At ~11.4 groups/s, ten-group intervals are sufficient for UI/logs.
        // Previously the published group count froze at the initial lock.
        if (framer.validGroups / 10L != beforeGroups / 10L) status("groups")
        if (framer.locked != publishedLock) {
            if (!framer.locked) {
                val stale = assembler.snapshot(stale = true)
                if (stale.pi != null) emit(RdsEvent.Station(stale, provenance()))
                assembler.reset()
            }
            publishedLock = framer.locked
            status(if (publishedLock) "locked" else "sync lost/timeout")
        }
    }

    fun gap(reason: String) {
        check(!closed && !ended && origin != null)
        val old = assembler.snapshot(stale = true)
        if (old.pi != null) emit(RdsEvent.Station(old, provenance()))
        framer.reset()
        assembler.reset()
        publishedLock = false
        recoveredSample = null
        status("gap: ${reason.take(120)}")
    }

    fun status(reason: String) {
        if (origin != null)
            emit(
                RdsEvent.Status(
                    framer.locked,
                    reason.take(160),
                    framer.validGroups,
                    framer.invalidBlocks,
                    framer.syncLosses,
                    provenance(),
                )
            )
    }

    fun endOfInput() {
        if (closed || ended || origin == null) return
        ended = true
        val old = assembler.snapshot(stale = true)
        if (old.pi != null) emit(RdsEvent.Station(old, provenance()))
        framer.reset()
        publishedLock = false
        status("eof")
    }

    override fun close() {
        closed = true
        origin = null
        framer.reset()
        assembler.reset()
    }
}
