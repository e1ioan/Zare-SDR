package dev.carpathian.sdr

import android.content.pm.ServiceInfo

/** USB acquisition continues even when its decoder produces no playable audio. */
@androidx.annotation.RequiresApi(29)
internal fun radioForegroundTypes(usb: Boolean): Int =
    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
        if (usb) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
