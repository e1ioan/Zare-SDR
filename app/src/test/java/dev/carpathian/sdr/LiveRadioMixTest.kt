package dev.carpathian.sdr

import android.media.AudioManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.carpathian.sdr.core.*
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LiveRadioMixTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private val prefs
        get() = app.getSharedPreferences("radio", 0)

    private lateinit var manager: AudioManager

    private val shadow
        get() = shadowOf(manager)

    private val live =
        object : SdrSource by TestToneSource() {
            override val capabilities = Capabilities("Live fixture", sampleRates = setOf(1_024_000))

            override fun stream(config: RadioConfig, listener: SdrSource.Listener) =
                error("Unexpected acquisition")
        }

    private fun withService(test: (RadioService) -> Unit) {
        val controller = Robolectric.buildService(RadioService::class.java).create()
        manager = controller.get().getSystemService(AudioManager::class.java)
        val previous = RadioService.radio.state.value
        try {
            test(controller.get())
        } finally {
            controller.destroy()
            RadioService.radio.mutable.value = previous
            prefs.edit().remove(MIX_LIVE_RADIO).commit()
        }
    }

    @Test
    fun liveStartsWithoutFocusAndSwitchCanChangeOnAirWithoutChangingRadioSettings() =
        withService { service ->
            assertFalse(prefs.getBoolean(MIX_LIVE_RADIO, false))
            prefs.edit().putBoolean(MIX_LIVE_RADIO, true).commit()
            shadow.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            var admitted = false
            RadioService.start(
                app,
                live,
                RadioConfig(),
                false,
                permitted = {
                    // The service has chosen its audio policy. Stop before native/USB acquisition.
                    admitted = true
                    assertNull(shadow.lastAudioFocusRequest)
                    val radio = RadioService.radio
                    radio.mutable.value =
                        radio.state.value.copy(
                            running = true,
                            sourceCapabilities = live.capabilities,
                            muted = true,
                            volume = .3f,
                        )
                    val before = radio.state.value
                    prefs.edit().putBoolean(MIX_LIVE_RADIO, false).commit()
                    assertTrue(
                        prefs.getBoolean(MIX_LIVE_RADIO, false)
                    ) // focus was denied; keep the previous choice
                    shadow.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                    prefs.edit().putBoolean(MIX_LIVE_RADIO, false).commit()
                    assertFalse(prefs.getBoolean(MIX_LIVE_RADIO, true))
                    val held = shadow.lastAudioFocusRequest.listener!!
                    prefs.edit().putBoolean(MIX_LIVE_RADIO, true).commit()
                    assertSame(held, shadow.lastAbandonedAudioFocusListener)
                    held.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
                    assertTrue(radio.state.value.running)
                    assertEquals(before.sourceId, radio.state.value.sourceId)
                    assertEquals(before.muted, radio.state.value.muted)
                    assertEquals(before.volume, radio.state.value.volume, 0f)
                    false
                },
            )
            service.onStartCommand(null, 0, 1)
            assertTrue(admitted)
        }

    @Test
    fun defaultLivePolicyRequestsFocus() = withService { service ->
        prefs.edit().remove(MIX_LIVE_RADIO).commit()
        shadow.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        RadioService.start(
            app,
            live,
            RadioConfig(),
            false,
            permitted = {
                fail("Focus was denied")
                false
            },
        )
        service.onStartCommand(null, 0, 1)
        assertNotNull(shadow.lastAudioFocusRequest)
        assertFalse(RadioService.radio.state.value.running)
    }

    @Test
    fun iqWavAndTestSignalStillRequestFocusWithMixEnabled() = withService { service ->
        prefs.edit().putBoolean(MIX_LIVE_RADIO, true).commit()
        shadow.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val iq =
            object : RecordedIqSource, SdrSource by live {
                override val replayConfig = RadioConfig()
                override val replayUtcMillis: Long? = null
                override val recordingPath = "test.sigmf"
                override val capabilities = live.capabilities.copy(kind = SourceKind.REPLAY)
            }
        RadioService.replay(app, iq, null)
        service.onStartCommand(null, 0, 1)
        val iqRequest = shadow.lastAudioFocusRequest
        assertNotNull(iqRequest)
        RadioService.play(app, File(app.cacheDir, "unused.wav"))
        service.onStartCommand(null, 0, 2)
        val wavRequest = shadow.lastAudioFocusRequest
        assertNotSame(iqRequest, wavRequest)
        RadioService.start(
            app,
            TestToneSource(),
            RadioConfig(),
            true,
            permitted = {
                fail("Test playback requires focus")
                false
            },
        )
        service.onStartCommand(null, 0, 3)
        assertNotSame(wavRequest, shadow.lastAudioFocusRequest)
        assertFalse(RadioService.radio.state.value.running)
        assertFalse(RadioService.player.state.value.active)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LiveRadioMixSettingTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun wholeLabeledSwitchTogglesAndTracksAChangedPreference() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val prefs = activity.get().getSharedPreferences("radio", 0)
        try {
            activity.get().setContent { MaterialTheme { LiveRadioMixSetting() } }
            val switch = compose.onNodeWithText("Mix live radio with other apps")
            switch.assertIsOff().performClick().assertIsOn()
            assertTrue(prefs.getBoolean(MIX_LIVE_RADIO, false))
            compose.runOnIdle { prefs.edit().remove(MIX_LIVE_RADIO).commit() }
            switch.assertIsOff()
        } finally {
            activity.pause().stop().destroy()
        }
    }
}
