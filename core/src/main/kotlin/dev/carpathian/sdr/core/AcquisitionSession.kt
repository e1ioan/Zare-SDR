package dev.carpathian.sdr.core

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Validated, single-use ownership boundary. No Android/audio/UI dependency. Backend callbacks and
 * commands are serialized on stream's caller thread. close cancels the backend immediately, never
 * waits for a callback/worker. Already in-flight consumer work must also respect its application
 * session token.
 */
class AcquisitionSession(
    val source: SdrSource,
    val config: RadioConfig,
    private val input: ReceiverInput = ReceiverInput.CU8,
) : AutoCloseable {
    enum class Phase {
        NEW,
        RUNNING,
        ENDED,
        CLOSED,
    }

    private val state = AtomicReference(Phase.NEW)
    private val backendClosed = AtomicBoolean(false)
    private val rejected = AtomicLong()
    private val gaps = AtomicLong()
    val rejectedBlocks: Long
        get() = rejected.get()

    val explicitDiscontinuities: Long
        get() = gaps.get()

    @Volatile private var owner: Thread? = null
    val phase: Phase
        get() = state.get()

    init {
        validateReceiver(source, config, input)
    }

    interface Listener {
        fun onReady(description: String)

        fun onBlock(block: BorrowedIqBlock)
    }

    fun stream(listener: Listener) {
        check(state.compareAndSet(Phase.NEW, Phase.RUNNING)) { "Acquisition session is single-use" }
        owner = Thread.currentThread()
        var ready = false
        var next = 0L
        var center = config.frequencyHz
        try {
            source.stream(
                config,
                object : SdrSource.Listener {
                    override fun onReady(description: String) {
                        if (phase != Phase.RUNNING) return
                        checkOwner()
                        check(!ready) { "Duplicate source ready callback" }
                        validateReceiver(
                            source,
                            config,
                            input,
                        ) // includes capabilities learned while opening
                        ready = true
                        listener.onReady(description)
                    }

                    override fun onIq(interleavedU8: ByteArray, count: Int) {
                        if (phase != Phase.RUNNING) return
                        // Legacy backends are explicit CU8 producers only.
                        val block =
                            try {
                                require(source.capabilities.sampleFormat == SampleFormat.CU8)
                                BorrowedIqBlock(interleavedU8, count, SampleFormat.CU8, next)
                            } catch (e: IllegalArgumentException) {
                                rejected.incrementAndGet()
                                throw e
                            }
                        onBlock(block)
                    }

                    override fun onBlock(block: BorrowedIqBlock) {
                        if (phase != Phase.RUNNING) return
                        try {
                            checkOwner()
                            check(ready) { "Source samples arrived before ready" }
                            require(
                                block.format == source.capabilities.sampleFormat &&
                                    block.format == input.format
                            ) {
                                "Source format changed without a new session"
                            }
                            require(
                                block.complexCount <=
                                    minOf(
                                        input.maxComplexSamples,
                                        source.capabilities.maxComplexSamplesPerBlock,
                                    )
                            ) {
                                "Source block exceeds input limit"
                            }
                            require(block.firstComplexSample >= next) {
                                "Source sample clock moved backwards"
                            }
                            require(
                                block.firstComplexSample == next || block.discontinuity != null
                            ) {
                                "Source sample gap requires an explicit discontinuity"
                            }
                            block.recordedCenterHz?.let { recorded ->
                                require(source is RecordedIqSource && recorded in source.capabilities.frequencyRangeHz)
                                require(recorded == center || block.discontinuity != null) {
                                    "Replay center change requires an explicit discontinuity"
                                }
                                center = recorded
                            }
                        } catch (e: RuntimeException) {
                            rejected.incrementAndGet()
                            throw e
                        }
                        next = block.firstComplexSample + block.complexCount
                        if (block.discontinuity != null) gaps.incrementAndGet()
                        listener.onBlock(block)
                    }
                },
            )
        } finally {
            state.compareAndSet(Phase.RUNNING, Phase.ENDED)
            closeBackend()
        }
    }

    fun tune(frequencyHz: Long) {
        checkOwner()
        check(phase == Phase.RUNNING)
        val caps = source.capabilities
        require(caps.canRetune) { "Source cannot retune its capture center" }
        require(caps.qualifiedModes.any {
            frequencyHz in it.frequencyRangeHz && config.sampleRate == it.sampleRate
        }) { "Frequency outside source range for this sample rate" }
        source.tune(frequencyHz)
    }

    fun setGain(index: Int?) = setControl(source.capabilities.gainControlId, index)

    fun setControl(id: String, value: Int?) {
        checkOwner()
        check(phase == Phase.RUNNING)
        source.setControl(id, value)
    }

    private fun checkOwner() {
        check(Thread.currentThread() === owner) {
            "Source callback/command must run on acquisition thread"
        }
    }

    private fun closeBackend() {
        if (backendClosed.compareAndSet(false, true)) source.close()
    }

    override fun close() {
        state.set(Phase.CLOSED)
        closeBackend()
    }

    companion object {
        fun validateReceiver(
            source: SdrSource,
            config: RadioConfig,
            input: ReceiverInput = ReceiverInput.CU8,
        ) {
            source.capabilities.validate(config)
            source.validateConfig(config)
            input.validate(config, source.capabilities.sampleFormat)
        }
    }
}
