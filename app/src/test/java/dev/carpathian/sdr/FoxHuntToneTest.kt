package dev.carpathian.sdr

import android.media.AudioTrack
import android.os.Looper
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, shadows = [FailingToneOutput::class])
@LooperMode(LooperMode.Mode.PAUSED)
class FoxHuntToneTest {
    private val callbacks = mutableListOf<Looper?>()
    private val tone = FoxHuntTone(RuntimeEnvironment.getApplication()) { callbacks += Looper.myLooper() }

    @After
    fun cleanUp() {
        tone.stop()
        shadowOf(Looper.getMainLooper()).idle()
        FailingToneOutput.workers.clear()
    }

    /** Wait for the failure to be posted without running the UI queue yet. */
    private fun failPlayback() {
        tone.start()
        val worker = requireNotNull(FailingToneOutput.workers.poll(5, TimeUnit.SECONDS))
        worker.join(5000)
        assertFalse(worker.isAlive)
    }

    @Test
    fun failedPlaybackTurnsOffOnMainAndCanBeRetried() {
        repeat(2) {
            failPlayback()
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(listOf(Looper.getMainLooper(), Looper.getMainLooper()), callbacks)
    }

    @Test
    fun explicitStopDiscardsQueuedFailure() {
        failPlayback()
        tone.stop()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(callbacks.isEmpty())
    }

    @Test
    fun pendingFailureFromThePreviousStartCannotTurnOffItsReplacement() {
        failPlayback()
        failPlayback()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(Looper.getMainLooper()), callbacks)
    }
}

@Implements(AudioTrack::class)
class FailingToneOutput {
    companion object {
        val workers = LinkedBlockingQueue<Thread>()

        @Suppress("UNUSED_PARAMETER")
        @Implementation
        @JvmStatic
        fun getMinBufferSize(rate: Int, channel: Int, encoding: Int): Int {
            workers.add(Thread.currentThread())
            throw IllegalStateException("Audio backend unavailable")
        }
    }
}
