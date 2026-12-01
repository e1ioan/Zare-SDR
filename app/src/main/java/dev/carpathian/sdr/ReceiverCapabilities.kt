package dev.carpathian.sdr

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import dev.carpathian.sdr.core.Capabilities
import dev.carpathian.sdr.core.RtlTcpSource
import dev.carpathian.sdr.devices.DeviceRegistry

/** Read-only capability discovery. Never opens USB, requests permission or starts a source. */
internal fun selectedReceiverCapabilities(
    context: Context,
    state: RadioState? = null,
): Capabilities? {
    if (state?.running == true) return state.sourceCapabilities
    if (
        !context
            .getSharedPreferences("usbBackend", Context.MODE_PRIVATE)
            .getBoolean("builtIn", true)
    )
        return RtlTcpSource.CAPABILITIES
    val devices =
        context
            .getSystemService(UsbManager::class.java)
            .deviceList
            .values
            .filter(DeviceRegistry::supports)
    return devices.singleOrNull()?.let { DeviceRegistry.capabilities(it) }
}

/** Persist the actual acquisition rate; RTL gain indices never describe RSP controls. */
internal fun RadioState.savedRadioConfig(frequencyHz: Long, draftRate: Int, draftGain: Int?) =
    dev.carpathian.sdr.core.RadioConfig(
        frequencyHz,
        if (running) config.sampleRate else draftRate,
        if (running) config.gainIndex else draftGain,
    )

@Composable
internal fun rememberReceiverCapabilities(state: RadioState? = null): Capabilities? {
    val context = LocalContext.current
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    revision++
                }
            }
        val filter =
            IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED).apply {
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    return remember(context, revision, state?.running, state?.sourceCapabilities) {
        selectedReceiverCapabilities(context, state)
    }
}
