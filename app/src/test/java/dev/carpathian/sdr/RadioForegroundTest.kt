package dev.carpathian.sdr

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class RadioForegroundTest {
    @Test
    fun usbIncludesConnectedDeviceEvenWithoutDecodedAudio() {
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            radioForegroundTypes(true),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            radioForegroundTypes(false),
        )
    }
}
