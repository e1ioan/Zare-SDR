package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DmrCallObservationTest {
    @Test
    fun presentationObservesTheRecordersSingleDrainEvenWhenAutoCaptureIsOff() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("dmr-auto-iq", 0).edit().clear().commit()
        val host = VoiceHost({ _, _, _ -> error("No acquisition or decoder requested") })
        val source = VoiceSource(IqClock("live", "s", 2000000, 438475000), 438475000)
        val start =
            VoiceCallEvent(
                VoiceCallEventKind.START,
                VoiceCallEventReason.VALIDATED_VOICE,
                source,
                25,
                0,
                VoiceCall(1, 6349, 9999, 1, VoicePrivacy.CLEAR, true, revision = 1, activityId = 1),
                sequence = 1,
            )
        val pending = AtomicReference(VoiceCallEventBatch(listOf(start), 0, listOf(start)))
        val timeline = DmrCallTimeline()
        val shown = AtomicReference(DmrCallTimelineSnapshot())
        val latch = CountDownLatch(1)
        val recorder =
            DmrAutoRecorder(
                context,
                host,
                drainEvents = {
                    pending
                        .getAndUpdate { it.copy(events = emptyList()) }
                        .also { batch ->
                            shown.set(timeline.accept(batch, 1000))
                            if (shown.get().calls.any { it.active }) latch.countDown()
                        }
                },
            )
        try {
            assertTrue(latch.await(3, TimeUnit.SECONDS))
            assertEquals(0, recorder.mode.value)
            assertFalse(recorder.recording)
            assertEquals(1, shown.get().calls.size)
            assertEquals(0L, recorder.queuedInputBytes)
        } finally {
            pending.set(VoiceCallEventBatch(emptyList(), 0, emptyList()))
            host.close()
        }
    }
}
