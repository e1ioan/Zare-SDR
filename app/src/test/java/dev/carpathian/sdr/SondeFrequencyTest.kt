package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SondeFrequencyTest {
    @Test
    fun typedFrequencyReplacesOldRadioFrequencyWithSupportedIqProfile() {
        val old =
            StationPreset(
                "x",
                "old",
                RadioConfig(100000000, 1024000, null),
                ReceiverSettings.DEFAULT,
                zoom = 8f,
            )
        val p = decoderProfile(old, "RS41", SondeFrequency.parse("403.275"))
        assertEquals(403275000L, p.radio.frequencyHz)
        assertEquals(1024000, p.radio.sampleRate)
        assertEquals(14, p.radio.gainIndex)
        assertTrue(p.muted)
        assertEquals(DemodMode.NFM, p.receiver.mode)
        assertTrue(
            dev.carpathian.sdr.core.decoders.rs41
                .Rs41IqDecoder()
                .accepts(p.radio.sampleRate, p.radio.frequencyHz)
        )
    }

    @Test
    fun quickTuneRemembersExactFrequencyAndRejectsInvalidStoredOrTypedValues() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("sonde-test", 0)
        prefs.edit().clear().commit()
        assertEquals(403000000L, SondeFrequency.initial(prefs, 100000000))
        assertEquals(402250000L, SondeFrequency.initial(prefs, 402250000))
        SondeFrequency.remember(prefs, 405135000)
        assertEquals(405135000L, SondeFrequency.initial(prefs, 402250000))
        for (text in listOf("100", "406.001", "400.149999", "NaN", "")) assertTrue(
            text,
            runCatching { SondeFrequency.parse(text) }.isFailure,
        )
        assertEquals(403123457L, SondeFrequency.parse("403.1234567"))
        assertTrue(
            runCatching {
                    decoderProfile(
                        StationPreset("x", "x", RadioConfig(), ReceiverSettings.DEFAULT),
                        "RS41",
                        100000000,
                    )
                }
                .isFailure
        )
    }
}
