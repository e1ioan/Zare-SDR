package dev.carpathian.sdr

import dev.carpathian.sdr.core.SampleFormat
import dev.carpathian.sdr.core.SigMfArchive
import dev.carpathian.sdr.core.signalid.Strength
import java.io.File

/** Exercise the same press-time gate, worker and reader as the target dialog. */
internal object TargetWidthChecks {
    @JvmStatic
    fun main(args: Array<String>) {
        val capture = File(args[0])
        val contents = SigMfArchive.inspect(capture)
        val recording = contents.recording
        val rate = recording.sampleRate
        val center = recording.segments.first().centerHz
        val target = 161979000L
        val start = recording.segments.first().globalIndex
        val n = 5L * rate
        val end = start + n
        val block = 4096
        check(
            rate == 1024000 &&
                center == 162000000L &&
                recording.format == SampleFormat.CU8 &&
                recording.samples >= n
        )
        for ((width, injectGaps) in
            listOf(26998 to false, 27000 to false, 26998 to true, 27000 to true)) {
            val h = Wp1Native.open(rate, block, center, 1, 0, 12500, false, -120f)
            val s = ReceiverSession(17, TestWp(h, block), center)
            val st = TestRadioState(TestConfig(center, rate), rate, sourceId = 17, replay = true)
            val radio = RadioController(s, st)
            val id = SignalIdentification(radio)
            val free = TestSlots.free(h)
            var first = start
            var progress = 0L
            try {
                val input = id.targetInput(st)
                check(id.identifySelection(input, target, width) == null)
                val deadline = System.nanoTime() + 3_000_000_000L
                while (TestSlots.free(h) != free - 1) {
                    check(System.nanoTime() < deadline)
                    Thread.sleep(2)
                }
                SigMfArchive.readBlocks(capture, contents) { hz, iq ->
                    check(
                        hz == center && iq.firstComplexSample == first && iq.discontinuity == null
                    )
                    val count = minOf(iq.complexCount.toLong(), end - first).toInt()
                    check(count in 1..block)
                    val gap = injectGaps && first - start in listOf(128L * block, 256L * block)
                    if (gap) {
                        check(id.state.value?.working == true)
                        advanceTargetGap(
                            s.displayEpoch,
                            s.targetReplaySeek,
                            true,
                            "Source sample gap",
                        )
                        radio.channelCommandRevision.incrementAndGet()
                        radio.state.value = st.copy(channelOffsetHz = 500)
                        id.inputChanged(s)
                    }
                    check(
                        Wp1Native.pushSlice(
                            h,
                            iq.bytes,
                            0,
                            count,
                            2,
                            first,
                            center,
                            s.displayEpoch.get().toInt(),
                            gap,
                        )
                    )
                    first += count
                    Thread.sleep(4)
                    val view = checkNotNull(id.state.value)
                    check(view.observedSamples >= progress)
                    progress = view.observedSamples
                    first < end
                }
                check(first == end) { "Replay did not reach the end of the five-second interval" }
                id.end(s, PoolRoute.Fence(s.displayEpoch.get().toInt(), first), true)
                val result = checkNotNull(id.state.value)
                val card = checkNotNull(result.card) { result.message }
                check(
                    card.plan.target == target &&
                        card.plan.selectedWidth == width &&
                        card.drops == 0L
                )
                if (width == 26998) check(card.proofs.isEmpty())
                else
                    check(
                        card.proofs.any {
                            it.name == "AIS A" &&
                                it.strength == Strength.CONFIRMED &&
                                it.check.contains("FCS")
                        }
                    )
                check(TestSlots.free(h) == free && !id.canActivate(result))
                if (injectGaps) {
                    check(card.gaps >= 2 && card.totalObserved > card.measured)
                    if (width == 26998) check(card.totalObserved == n)
                }
                s.displayEpoch.incrementAndGet()
                radio.channelCommandRevision.incrementAndGet()
                id.invalidate(s, "IQ reception stopped.")
                check(id.state.value?.card === card)
                println(
                    "PASS sourceSamples=[$start,$end) target=$target width=$width readerWidth=${card.plan.selectedWidth} proofs=${card.proofs.map { it.name + " " + it.strength + " " + it.check }} gaps=${card.gaps} drops=${card.drops}"
                )
            } finally {
                id.end(s, null, false)
                id.dismiss()
                Wp1Native.close(h)
            }
        }
    }
}
