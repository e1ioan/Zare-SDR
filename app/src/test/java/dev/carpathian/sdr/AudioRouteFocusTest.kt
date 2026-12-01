package dev.carpathian.sdr

import android.content.Intent
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AudioRouteFocusTest {
    @Test
    fun unpluggingHeadphonesDoesNotStopTheServiceOrReleaseFocus() {
        val context = RuntimeEnvironment.getApplication()
        val reasons = mutableListOf<String>()
        val gate = AudioFocusGate(context) { reasons.add(it) }
        try {
            assertTrue(gate.acquire())
            context.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(reasons.isEmpty())
            assertTrue(gate.acquire())
        } finally {
            gate.close()
        }
    }

    @Test
    fun temporaryFocusLossResumesOnlyOnGainAndExplicitReleaseCancelsResume() {
        val context = RuntimeEnvironment.getApplication()
        val changes = mutableListOf<Boolean>()
        val reasons = mutableListOf<String>()
        val gate =
            AudioFocusGate(context, onTemporaryChange = { changes.add(it) }) { reasons.add(it) }
        val manager = context.getSystemService(AudioManager::class.java)
        val shadow = org.robolectric.Shadows.shadowOf(manager)
        assertTrue(gate.acquire())
        val listener = shadow.lastAudioFocusRequest.listener!!
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(listOf(true), changes)
        assertTrue(reasons.isEmpty())
        assertFalse(gate.acquire())
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(listOf(true, false), changes)
        assertTrue(gate.acquire())
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        gate.release()
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(listOf(true, false, true), changes) // no delayed restart after Stop
        assertTrue(gate.acquire())
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertTrue(reasons.isEmpty())
        shadow.lastAudioFocusRequest.listener!!.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(1, reasons.size)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(listOf(true, false, true), changes)
        gate.close()
    }

    @Test
    fun mixingLeavesAnotherPlayerInFocusInBothStartOrders() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(AudioManager::class.java)
        val shadow = shadowOf(manager)
        val gate = AudioFocusGate(context) { fail(it) }
        val other =
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setOnAudioFocusChangeListener {}
                .build()
        try {
            manager.requestAudioFocus(other)
            val before = shadow.lastAudioFocusRequest
            assertTrue(gate.acquire(mixLive = true))
            assertSame(before, shadow.lastAudioFocusRequest)
            gate.release()
            assertNull(shadow.lastAbandonedAudioFocusRequest)
            manager.abandonAudioFocusRequest(other)
            assertTrue(gate.acquire(mixLive = true))
            manager.requestAudioFocus(other)
            assertTrue(gate.mixing)
            assertFalse(gate.outputSuspended)
            gate.close()
            assertSame(other, shadow.lastAbandonedAudioFocusRequest)
        } finally {
            gate.close()
            manager.abandonAudioFocusRequest(other)
        }
    }

    @Test
    fun switchingLivePolicyReleasesOnlyZareAndRejectsStaleLoss() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(AudioManager::class.java)
        val shadow = shadowOf(manager)
        val changes = mutableListOf<Boolean>()
        val gate = AudioFocusGate(context, { changes.add(it) }) { fail(it) }
        try {
            assertTrue(gate.acquire())
            val old = shadow.lastAudioFocusRequest.listener!!
            old.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            assertTrue(gate.acquire(mixLive = true))
            assertSame(old, shadow.lastAbandonedAudioFocusListener)
            assertEquals(listOf(true, false), changes)
            old.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
            shadow.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            assertFalse(gate.acquire())
            assertTrue(gate.mixing)
            shadow.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            assertTrue(gate.acquire())
            assertFalse(gate.mixing)
            assertNotSame(old, shadow.lastAudioFocusRequest.listener)
            old.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
            assertTrue(gate.acquire())
        } finally {
            gate.close()
        }
    }

    private fun callDuringMix(useCallback: Boolean) {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(AudioManager::class.java)
        val changes = mutableListOf<Boolean>()
        val gate = AudioFocusGate(context, { changes.add(it) }) { fail(it) }
        fun mode(value: Int) {
            manager.mode = value
            if (useCallback) shadowOf(Looper.getMainLooper()).idle() else gate.refreshCallMode()
        }
        try {
            mode(AudioManager.MODE_RINGTONE)
            assertTrue(gate.acquire(mixLive = true))
            assertTrue(gate.outputSuspended)
            mode(AudioManager.MODE_IN_COMMUNICATION)
            mode(AudioManager.MODE_NORMAL)
            mode(AudioManager.MODE_IN_CALL)
            assertEquals(listOf(true, false, true), changes)
            gate.release()
            mode(AudioManager.MODE_NORMAL)
            assertEquals(listOf(true, false, true), changes)
        } finally {
            gate.close()
            manager.mode = AudioManager.MODE_NORMAL
        }
    }

    @Test fun callSuspendsOnlyMixedOutputOnLegacyAndroid() = callDuringMix(false)

    @Test
    @Config(sdk = [33])
    fun callSuspendsOnlyMixedOutputWithAndroidModeCallback() = callDuringMix(true)
}
