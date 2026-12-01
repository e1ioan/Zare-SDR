package dev.carpathian.sdr

import com.google.gson.JsonParser
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow

// Host boundary doubles only for Service, UI state and source selection. The compiled
// request owner, PoolRoute, DSP/JNI, real WP1 pool, primary VFO and FFT are unchanged.
internal data class TestConfig(val frequencyHz: Long, val sampleRate: Int)

internal typealias RadioState = TestRadioState

internal data class TestRadioState(
    val config: TestConfig,
    val usableBandwidthHz: Int,
    val running: Boolean = true,
    val status: String = "Live",
    val replay: Boolean = false,
    val sourceId: Long = 1,
    val samples: Long = 1,
    val channelOffsetHz: Int = 0,
)

internal data class TestWp(val handle: Long, val sliceSize: Int)

internal class ReceiverSession(val id: Long, val wp1: TestWp, val center: Long) {
    val centerHz = AtomicLong(center)
    val requestedCenter = AtomicLong()
    val requestedGain = AtomicReference<Any?>(null)
    val displayEpoch = AtomicLong()
    val targetReplaySeek = AtomicLong()
    val targetTuningRevision = AtomicLong()
    val alive = AtomicBoolean(true)
    @Volatile var identifyEnding = false

    fun isPoolInputCurrent(generation: Int, hz: Long) =
        alive.get() &&
            requestedCenter.get() == 0L &&
            requestedGain.get() == null &&
            generation == displayEpoch.get().toInt() &&
            hz == centerHz.get()
}

internal class RadioController(@Volatile var session: ReceiverSession?, s: TestRadioState) {
    val state = MutableStateFlow(s)
    val channelCommandRevision = AtomicLong()
}

internal data class TestWav(val active: Boolean)

internal object RadioService {
    object player {
        val state = MutableStateFlow(TestWav(false))
    }
}

internal object TestSlots {
    external fun free(h: Long): Int

    external fun churn(h: Long): Boolean
}

internal object OwnerChecks {
    private fun until(message: String, timeoutMs: Long = 4000, f: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1000000
        while (!f()) {
            check(System.nanoTime() < deadline) { message }
            Thread.sleep(5)
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val data =
            JsonParser.parseString(File(args[0]).readText())
                .asJsonArray
                .first { it.asJsonObject["name"].asString == "four" }
                .asJsonObject
        val center = data["center"].asLong
        val target = data["target"].asLong
        val rate = data["rate"].asInt
        val block = 4096
        val handle = Wp1Native.open(rate, block, center, 1, 0, 12500, false, -120f)
        val s = ReceiverSession(1, TestWp(handle, block), center)
        val st = TestRadioState(TestConfig(center, rate), rate)
        val radio = RadioController(s, st)
        val owner = SignalIdentification(radio)
        val free = TestSlots.free(handle)
        var first = 0L
        fun id() {
            owner.identify(target)
        }
        fun attached() {
            until("reader not attached") {
                TestSlots.free(handle) == free - 1 && owner.state.value?.working == true
            }
        }
        fun released() {
            until("reader still attached") { TestSlots.free(handle) == free }
        }
        try {
            check(free >= 2 && TestSlots.churn(handle))
            check(TestSlots.free(handle) == free)
            println(
                "PASS independently attaching and detaching two readers, 160 control operations per kind"
            )
            val selecting = owner.targetInput(st)
            check(selecting.status == TargetIq.READY)
            check(owner.targetInput(st.copy(samples = 0)).status == TargetIq.STARTING)
            check(owner.targetInput(st.copy(running = false)).status == TargetIq.STOPPED)
            check(
                owner.targetInput(st.copy(running = false, status = "USB unplugged")).status ==
                    TargetIq.DISCONNECTED
            )
            check(
                owner
                    .targetInput(
                        st.copy(replay = true, running = false, status = "Replay complete")
                    )
                    .status == TargetIq.EOF
            )
            check(
                owner.targetInput(st.copy(config = TestConfig(center, 32000))).status ==
                    TargetIq.UNSUPPORTED
            )
            RadioService.player.state.value = TestWav(true)
            check(owner.targetInput(st).status == TargetIq.WAV)
            RadioService.player.state.value = TestWav(false)
            check(free == TestSlots.free(handle) && owner.state.value == null)
            advanceTargetGap(
                s.displayEpoch,
                s.targetReplaySeek,
                true,
                "Replay seek to sample 61440",
            )
            check(owner.identifySelection(selecting, target, 26998) != null)
            check(owner.state.value == null && TestSlots.free(handle) == free)
            val fresh = owner.targetInput(st)
            radio.session = ReceiverSession(2, s.wp1, center)
            radio.state.value = st.copy(sourceId = 2)
            check(owner.identifySelection(fresh, target, 27000) != null)
            check(owner.state.value == null && TestSlots.free(handle) == free)
            radio.session = s
            radio.state.value = st
            advanceTargetGap(s.displayEpoch, s.targetReplaySeek, true, "Source sample gap")
            check(owner.identifySelection(fresh, target, 27000) == null)
            attached()
            check(owner.state.value?.generation == s.displayEpoch.get())
            owner.dismiss()
            released()
            s.displayEpoch.set(0) // The existing IQ fixture starts at generation zero.
            println(
                "PASS stale seek and replacement rejected without attaching; ordinary gap admitted one fresh reader"
            )
            radio.state.value = st.copy(running = false)
            id()
            check(owner.state.value!!.message.contains("Start an IQ"))
            radio.state.value = st
            RadioService.player.state.value = TestWav(true)
            id()
            check(owner.state.value!!.message.contains("WAV"))
            RadioService.player.state.value = TestWav(false)
            owner.identify(center + rate)
            check(owner.state.value!!.message.contains("outside"))
            owner.identify(center + rate / 2 - 500)
            check(owner.state.value!!.message.contains("band edge"))
            released()
            id()
            attached()
            val original = owner.state.value!!.token
            repeat(30) { id() }
            check(owner.state.value!!.token > original)
            attached()
            owner.dismiss()
            released()
            check(owner.state.value == null)
            id()
            attached()
            radio.channelCommandRevision.incrementAndGet()
            s.requestedGain.set(Any())
            check(owner.targetInput(st).status == TargetIq.STARTING)
            s.displayEpoch.incrementAndGet()
            owner.inputChanged(s)
            Thread.sleep(250)
            check(owner.state.value?.working == true)
            check(TestSlots.free(handle) == free - 1)
            s.requestedGain.set(null)
            owner.invalidate(s, "Receiver retuned.")
            released()
            check(owner.state.value?.message == "Receiver retuned.")
            check(owner.state.value?.working == false)
            s.displayEpoch.set(0)
            val other = ReceiverSession(2, TestWp(handle, block), center)
            radio.session = other
            radio.state.value = st.copy(sourceId = 2)
            id()
            attached()
            owner.invalidate(s)
            check(owner.state.value?.source == 2L)
            owner.end(other, null, false)
            released()
            check(owner.state.value?.working == false)
            check(owner.state.value?.source == 2L)
            radio.session = s
            radio.state.value = st
            val held = ArrayList<Long>()
            try {
                repeat(free) {
                    held +=
                        SignalIdNative.open(handle, rate, center, target, block, 8, rate, 15000, 0)
                }
                id()
                until("busy reason") { owner.state.value?.working == false }
                check(owner.state.value!!.message.contains("busy"))
            } finally {
                held.forEach {
                    SignalIdNative.retire(it)
                    check(SignalIdNative.detach(it))
                    SignalIdNative.close(it)
                }
            }
            id()
            attached()
            until("stalled source did not terminate", 11500) { owner.state.value?.working == false }
            check(owner.state.value!!.message.contains("stalled"))
            released()
            id()
            attached()
            RandomAccessFile(data["file"].asString, "r").use { input ->
                val bytes = ByteArray(block * 8)
                while (first < data["samples"].asLong) {
                    val n = minOf(block.toLong(), data["samples"].asLong - first).toInt()
                    input.readFully(bytes, 0, n * 8)
                    check(Wp1Native.pushSlice(handle, bytes, 0, n, 8, first, center, 0, false))
                    first += n
                    Thread.sleep(4)
                }
            }
            owner.end(s, PoolRoute.Fence(0, first), true)
            released()
            val v = checkNotNull(owner.state.value)
            check(
                !v.working &&
                    v.card?.short == true &&
                    v.card.features.count == 4 &&
                    v.card.measured == first &&
                    v.card.proofs.isEmpty()
            ) {
                "unexpected sealed EOF " + v.message
            }
            check(s.identifyEnding && !owner.canActivate(v))
            // Exercise the production press-time guard apart from the sealed EOF rule.
            s.identifyEnding = false
            check(owner.canActivate(v))
            s.displayEpoch.incrementAndGet()
            check(owner.canActivate(v))
            radio.channelCommandRevision.incrementAndGet()
            check(owner.canActivate(v))
            s.displayEpoch.decrementAndGet()
            s.targetReplaySeek.incrementAndGet()
            check(!owner.canActivate(v))
            s.targetReplaySeek.decrementAndGet()
            s.targetTuningRevision.incrementAndGet()
            check(!owner.canActivate(v))
            s.targetTuningRevision.decrementAndGet()
            radio.state.value = st.copy(config = st.config.copy(sampleRate = rate * 2))
            check(!owner.canActivate(v))
            radio.state.value = st
            radio.session = other
            check(!owner.canActivate(v))
            radio.session = s
            check(!owner.canActivate(v.copy(target = target + 6250)))
            owner.invalidate(s, "IQ reception stopped.")
            check(owner.state.value?.card === v.card)
            owner.dismiss()
            check(!owner.canActivate(v))
            println("PASS EOF, epoch/seek, target, rate, source and stale-token activation guards")
            println(
                "PASS stopped, WAV, outside span, band edge, supersede x30, cancel, revision, source replacement, busy, stall, sealed short EOF and zero leftover slots"
            )
            val snap = LongArray(16)
            check(Wp1Native.snapshot(handle, snap))
            check(snap[6] == 0L && snap[8] == 0L) { "peer VFO/FFT skipped blocks" }
            println("PASS primary VFO and spectrum ran alongside the request without skips")
            owner.captureSpectrum(target, 60000)
            check(owner.state.value!!.message.contains("power only"))
            released()
            owner.captureSpectrum(target, 18000)
            attached()
            val tone = ByteArray(block * 8)
            val buffer = java.nio.ByteBuffer.wrap(tone).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            repeat(block) { n ->
                val phase = 2 * Math.PI * (target - center) * n / rate
                buffer.putFloat((.2 * kotlin.math.cos(phase)).toFloat())
                buffer.putFloat((.2 * kotlin.math.sin(phase)).toFloat())
            }
            val stopAt = first + 2L * rate + 4 * block
            while (first < stopAt) {
                check(Wp1Native.pushSlice(handle, tone, 0, block, 8, first, center, 0, false))
                first += block
                Thread.sleep(4)
            }
            until("spectrogram not completed") { owner.state.value?.working == false }
            released()
            val painted = checkNotNull(owner.state.value?.card)
            check(
                painted.measured == 2L * rate && painted.plan.flags == 0 && painted.proofs.isEmpty()
            )
            checkNotNull(
                painted.features.analysisIq?.spectrogram(
                    dev.carpathian.sdr.core.signalid.SignalTimeRange(10.0, 160.0),
                    dev.carpathian.sdr.core.signalid.SpectrogramView.RF,
                )
            )
            owner.captureSpectrum(target, 18000)
            attached()
            check(owner.state.value?.card === painted)
            owner.invalidate(s, "IQ source changed.")
            released()
            check(
                owner.state.value?.card === painted &&
                    owner.state.value?.message == "IQ source changed."
            )
            owner.captureSpectrum(target, 18000)
            attached()
            owner.dismiss()
            released()
            check(st == radio.state.value && s.requestedCenter.get() == 0L)
            check(Wp1Native.snapshot(handle, snap) && snap[6] == 0L && snap[8] == 0L)
            println(
                "PASS 2 s frozen capture, zero protocol flags/proofs, wide fallback, retained capture, source interruption, recapture and dismissal; original RF center and VFO/FFT skip counters unchanged"
            )
        } finally {
            owner.dismiss()
            owner.end(s, null, false)
            Wp1Native.close(handle)
        }
    }
}
