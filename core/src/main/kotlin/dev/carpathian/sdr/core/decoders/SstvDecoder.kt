package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.decoders.robot36.Recovery

/**
 * Shared fixed-clock SSTV plugin. Strict PD frames plus VIS-aligned recovery after strict
 * synchronization loss. Recovery is processed in fixed 64-sample blocks, independently of source
 * block boundaries. Scope snapshots never imply a known frame origin or complete/valid rows.
 */
class SstvDecoder(private val mode: SstvMode = SstvMode.AUTO, private val scopeRows: Int = 496) :
    PcmDecoder {
    init {
        require(scopeRows in 1..ImageSnapshot.MAX_SCOPE_ROWS)
    }

    override val id = "sstv"
    override val sampleRate = 16000

    override fun open(emit: (DecoderOutput) -> Unit): DecoderSession =
        object : DecoderSession {
            var recovery = Recovery(mode.recoveryName)
            var clock = DecoderClock(sampleRate, sampleRate, 0)
            var base = 0L
            var end = 0L
            var header = 0L
            var sync = 0L
            var lines = 0L
            var nextScope = 0L
            var opened = false
            var pdActive = false
            var pdFirstTick: Long? = null
            var pdMode = ""
            var recoverPd = false
            var alignedStart: Long? = null
            var alignedMode = ""
            var lastRows = 0
            var latestAligned: DecoderOutput.Image? = null
            var terminal = false
            var ended = false
            val scratch = FloatArray(64)
            var used = 0
            val pd =
                PdSstvDecoder(
                        if (mode == SstvMode.AUTO) PdMode.supported.map { it.name }.toSet()
                        else setOf(mode.label)
                    )
                    .open { event ->
                        val accepted =
                            when (event) {
                                is DecoderOutput.Detected ->
                                    mode == SstvMode.AUTO || event.mode == mode.label
                                is DecoderOutput.Image ->
                                    mode == SstvMode.AUTO || event.frame.mode == mode.label
                                is DecoderOutput.Status ->
                                    mode == SstvMode.AUTO ||
                                        mode.label in PdMode.supported.map { it.name }
                            }
                        if (accepted) {
                            when (event) {
                                is DecoderOutput.Detected -> {
                                    opened = true
                                    pdActive = true
                                    pdFirstTick = event.firstTick
                                    pdMode = event.mode
                                    recoverPd = false
                                }
                                is DecoderOutput.Image ->
                                    if (event.disposition != Disposition.PROGRESS) {
                                        pdActive = false
                                        recoverPd = event.disposition == Disposition.PARTIAL
                                    }
                                is DecoderOutput.Status -> Unit
                            }
                            val recoveryContinues =
                                event is DecoderOutput.Image &&
                                    event.disposition == Disposition.PARTIAL &&
                                    alignedStart == event.firstTick &&
                                    alignedMode == event.frame.mode
                            // This is one transmission: let recovery finish it before the
                            // coordinator closes automatic recording or retains a terminal image.
                            if (!recoveryContinues) emit(event)
                        }
                    }

            fun name() =
                recovery
                    .mode()
                    .replace("Robot 36 Color", "Robot36")
                    .replace("Robot 72 Color", "Robot72")
                    .replace("PD ", "PD")
                    .replace("Martin 1", "Martin M1")
                    .replace("Martin 2", "Martin M2")
                    .replace("Scottie 1", "Scottie S1")
                    .replace("Scottie 2", "Scottie S2")

            fun frame(disposition: Disposition) {
                val start = alignedStart ?: return
                // A validated recovery VIS can retain the image after strict PD loses sync.
                // Keep strict PD as the sole frame producer while it is healthy.
                if (alignedMode.startsWith("PD") && !recoverPd) return
                if (recovery.rows() <= 0) return
                val damaged = recovery.predictions() > 0
                val image =
                    DecoderOutput.Image(
                        ImageSnapshot(
                            name(),
                            recovery.width(),
                            recovery.height(),
                            recovery.rows(),
                            recovery.frame(),
                        ),
                        if (disposition == Disposition.COMPLETE && damaged) Disposition.PARTIAL
                        else disposition,
                        start,
                        end - 1,
                        sampleRate,
                        if (damaged)
                            "Timing extrapolated through missing sync; image may contain damaged lines"
                        else "",
                        clock,
                    )
                latestAligned = image
                emit(image)
            }

            fun consume(block: FloatArray) {
                // Keep both engines at the same bounded input frontier. A large caller
                // block must not let strict PD finish before recovery sees its header.
                pd.process(block, block.size, end - block.size)
                recovery.process(block)
                if (recovery.headers() != header) {
                    if (!terminal)
                        latestAligned?.let {
                            emit(
                                it.copy(
                                    disposition = Disposition.PARTIAL,
                                    reason = "New SSTV header interrupted image",
                                    lastTick = end - 1,
                                )
                            )
                        }
                    latestAligned = null
                    header = recovery.headers()
                    alignedStart = null
                    if (name() != "Raw") {
                        val isPd = name().startsWith("PD")
                        if (isPd) recoverPd = !pdActive
                        alignedMode = name()
                        val recoveryStart = base + recovery.headerTick()
                        val pdStart = pdFirstTick
                        val samePdHeader =
                            isPd &&
                                pdMode == name() &&
                                pdStart != null &&
                                kotlin.math.abs(pdStart - recoveryStart) <= sampleRate / 10
                        // Coordinator identity and automatic recording share the original
                        // detection tick even when recovery takes over the same VIS header.
                        alignedStart = if (samePdHeader) pdStart else recoveryStart
                        lastRows = 0
                        terminal = false
                        opened = true
                        if (!isPd || !samePdHeader)
                            emit(DecoderOutput.Detected(name(), alignedStart!!, sampleRate, clock))
                    }
                }
                if (recovery.syncs() != sync) {
                    sync = recovery.syncs()
                    if (!opened && name() != "Raw") {
                        opened = true
                        emit(DecoderOutput.Detected(name(), base, sampleRate, clock))
                    }
                }
                if (name() != alignedMode && alignedStart != null) {
                    if (!terminal)
                        latestAligned?.let {
                            emit(
                                it.copy(
                                    disposition = Disposition.PARTIAL,
                                    reason = "Recovery changed mode",
                                    lastTick = end - 1,
                                )
                            )
                        }
                    alignedStart = null
                    latestAligned = null
                    terminal = true
                }
                if (alignedStart != null && !terminal && recovery.rows() != lastRows) {
                    lastRows = recovery.rows()
                    if (lastRows == recovery.height()) {
                        frame(Disposition.COMPLETE)
                        terminal = !alignedMode.startsWith("PD") || recoverPd
                    } else if (lastRows % 8 == 0) frame(Disposition.PROGRESS)
                }
                if (recovery.lines() != lines && end >= nextScope) {
                    lines = recovery.lines()
                    nextScope = end + sampleRate / 3
                    scopeImage()
                }
            }

            fun scopeImage() {
                emit(
                    DecoderOutput.Image(
                        ImageSnapshot.recoveryScope(name(), scopeRows, recovery.scope(scopeRows)),
                        Disposition.PROGRESS,
                        base,
                        end - 1,
                        sampleRate,
                        "Rolling recovery scope; frame alignment and valid row count unknown",
                        clock,
                        ImageKind.RECOVERY_SCOPE,
                    )
                )
            }

            override fun reset(clock: DecoderClock, reason: String) {
                if (!terminal) frame(Disposition.PARTIAL)
                this.clock = clock
                recovery = Recovery(mode.recoveryName)
                header = 0
                sync = 0
                lines = 0
                nextScope = 0
                opened = false
                pdActive = false
                pdFirstTick = null
                pdMode = ""
                recoverPd = false
                alignedStart = null
                alignedMode = ""
                latestAligned = null
                lastRows = 0
                terminal = false
                used = 0
                ended = false
                base =
                    kotlin.math
                        .ceil(clock.sourceFirstSample.toDouble() * sampleRate / clock.sourceRate)
                        .toLong()
                end = base
                pd.reset(clock, reason)
            }

            override fun process(pcm: FloatArray, count: Int, firstSample: Long) {
                check(!ended)
                for (i in 0 until count) {
                    scratch[used++] = pcm[i].let { if (it.isFinite()) it else 0f }
                    end = firstSample + i + 1
                    if (used == scratch.size) {
                        consume(scratch)
                        used = 0
                    }
                }
            }

            override fun endOfInput() {
                if (ended) return
                ended = true
                if (used > 0) {
                    consume(scratch.copyOf(used))
                    used = 0
                }
                recovery.finish()
                if (recovery.lines() > 0) scopeImage()
                pd.endOfInput()
                if (!terminal && recovery.rows() == recovery.height()) {
                    frame(Disposition.COMPLETE)
                    terminal = true
                }
                if (!terminal) {
                    frame(Disposition.PARTIAL)
                    terminal = true
                }
            }

            override fun close() {
                if (!terminal) {
                    frame(Disposition.CANCELLED)
                    terminal = true
                }
                pd.close()
            }
        }
}
