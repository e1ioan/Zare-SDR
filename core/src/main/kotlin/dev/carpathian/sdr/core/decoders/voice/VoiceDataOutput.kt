package dev.carpathian.sdr.core.decoders.voice

/** Bounded packet/review outputs. Every operation is called under VoiceHost's existing lock. */
internal class VoiceDataOutput {
    private val reviewEvents = ArrayDeque<VoiceUnverifiedFrame>()
    private val dataEvents = ArrayDeque<VoiceDataEvent>()
    private var dataSequence = 0L
    private var dataDrops = 0L
    private var dataDiscarded = 0L
    private var dataRejected = 0L
    private var dataHighWater = 0
    var dataGeneration: Long? = null
        private set

    private var dataDiagnostics = VoiceDataStats()
    private var retiredDataDiagnostics = VoiceDataStats()

    fun reject(count: Int) {
        dataRejected += count
    }

    fun clearReview() {
        reviewEvents.clear()
    }

    fun clear() {
        dataDiscarded += dataEvents.size
        dataEvents.clear()
        reviewEvents.clear()
    }

    fun retire() {
        retiredDataDiagnostics += dataDiagnostics
        dataDiagnostics = VoiceDataStats()
        dataGeneration = null
    }

    fun publish(
        batch: VoiceBatch,
        expected: VoiceSource?,
        through: Long,
        ticket: Long,
        inputGeneration: Long?,
        sourceFirst: Long,
        showUnverifiedFrames: Boolean,
        reviewEpoch: Long,
    ): Long? {
        var currentInputGeneration = inputGeneration
        batch.dataDiagnostics?.let { dataDiagnostics = it }
        if (batch.dataGeneration != null && batch.dataGeneration != dataGeneration) {
            clear()
            dataGeneration = batch.dataGeneration
        }
        // EOF can reveal a final input-form transition; apply the same retirement gate there.
        if (batch.inputGeneration != null && batch.inputGeneration != currentInputGeneration) {
            clear()
            currentInputGeneration = batch.inputGeneration
        }
        if (showUnverifiedFrames && batch.reviewEpoch == reviewEpoch)
            for (e in batch.unverified.take(32)) {
                if (
                    e.source == expected &&
                        e.revision == ticket &&
                        e.nativeGeneration == dataGeneration &&
                        e.inputGeneration == currentInputGeneration &&
                        e.first.sample >= sourceFirst &&
                        e.last.sample < through
                ) {
                    if (reviewEvents.size == 64) reviewEvents.removeFirst()
                    reviewEvents.addLast(e.withReviewEpoch(reviewEpoch))
                }
            }
        dataRejected += (batch.data.size - VoiceHost.MAX_DATA_BATCH).coerceAtLeast(0)
        for (e in batch.data.take(VoiceHost.MAX_DATA_BATCH)) {
            if (
                e.source != expected ||
                    e.revision != ticket ||
                    e.nativeGeneration != dataGeneration ||
                    e.inputGeneration != currentInputGeneration ||
                    e.first.sample < sourceFirst ||
                    e.last.sample >= through
            ) {
                ++dataRejected
                continue
            }
            if (dataEvents.size == VoiceHost.DATA_CAPACITY) {
                dataEvents.removeFirst()
                ++dataDrops
            }
            dataEvents.addLast(e.copy(sequence = ++dataSequence))
            dataHighWater = maxOf(dataHighWater, dataEvents.size)
        }
        return currentInputGeneration
    }

    fun drainReview(): List<VoiceUnverifiedFrame> =
        reviewEvents.toList().also { reviewEvents.clear() }

    fun drain(revision: Long, source: VoiceSource?): VoiceDataEventBatch {
        val result =
            VoiceDataEventBatch(
                dataEvents.toList(),
                revision,
                source,
                dataDrops,
                dataDiscarded,
                dataRejected,
            )
        dataEvents.clear()
        return result
    }

    fun snapshot() =
        VoiceDataSnapshot(
            dataDiagnostics,
            retiredDataDiagnostics + dataDiagnostics,
            dataEvents.size,
            dataHighWater,
            dataDrops,
            dataDiscarded,
            dataRejected,
        )
}
