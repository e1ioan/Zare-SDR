package dev.carpathian.sdr

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Looper
import dev.carpathian.sdr.devices.DeviceRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ReceiverUsbLabelTest {
    // Android 9 hides the UsbDevice constructor from the public SDK.
    private fun device(path: String, vendor: Int, product: Int, label: String?): UsbDevice {
        val text = String::class.java
        val int = Integer.TYPE
        return UsbDevice::class
            .java
            .getConstructor(text, int, int, int, int, int, text, text, text, text)
            .newInstance(path, vendor, product, 0, 0, 0, null, label, "1.0", null)
    }

    @Test
    fun stoppedTitleTracksAttachedHardwareBeforePermissionAndClearsOnDetach() {
        val context = RuntimeEnvironment.getApplication() as Context
        val manager = context.getSystemService(UsbManager::class.java)
        val bus = shadowOf(manager)
        val a = device("1", 0x1df7, 0x3000, null)
        val b = device("2", 0x1df7, 0x3050, null)
        val rtl = device("3", 0x0bda, 0x2838, "NESDR SMArt v5")
        bus.addOrUpdateUsbDevice(device("4", 0x1234, 0x5678, "Keyboard"), false)
        bus.addOrUpdateUsbDevice(a, false)
        lateinit var discovery: UsbDiscovery
        var inventory = UsbInventory()
        discovery = UsbDiscovery(context, { inventory = discovery.inventory() }) { _, _ -> }
        val stopped = RadioState(rsp = true, sourceCapabilities = RspSource.RSP1B_CAPABILITIES)
        fun broadcast(action: String) {
            context.sendBroadcast(Intent(action))
            shadowOf(Looper.getMainLooper()).idle()
        }
        discovery.register()
        try {
            inventory = discovery.inventory()
            fun title() = receiverSourceLabel(stopped, false, inventory)
            assertEquals("RSP1A", title())
            bus.removeUsbDevice(a)
            broadcast(UsbManager.ACTION_USB_DEVICE_DETACHED)
            assertEquals("No USB receiver", title())
            bus.addOrUpdateUsbDevice(b, false)
            broadcast(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            assertEquals("RSP1B", title())
            bus.addOrUpdateUsbDevice(rtl, false)
            broadcast(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            assertEquals("RSP1B + NESDR SMArt v5", title())
            bus.removeUsbDevice(b)
            broadcast(UsbManager.ACTION_USB_DEVICE_DETACHED)
            assertEquals("NESDR SMArt v5", title())
            assertFalse(manager.hasPermission(rtl))
            assertEquals(
                BuiltInRtlSource.CAPABILITIES.ratePreferenceId,
                DeviceRegistry.capabilities(rtl)?.ratePreferenceId,
            )
            assertEquals(
                "RTL-SDR",
                DeviceRegistry.capabilities(device("5", 0x0bda, 0x2832, null))?.name,
            )
        } finally {
            discovery.unregister()
        }
    }

    @Test
    fun activeSourcesTakePrecedenceAndStoppedReplayReturnsToAttachedReceiver() {
        val usb = UsbInventory(receiverLabel = "RSP1A")
        val live = RadioState(running = true, sourceCapabilities = RspSource.RSP1B_CAPABILITIES)
        val replay = live.copy(replay = true)
        assertEquals("RSP1B", receiverSourceLabel(live, false, usb))
        assertEquals("IQ replay", receiverSourceLabel(replay, false, usb))
        assertEquals("FM test", receiverSourceLabel(live.copy(simulated = true), false, usb))
        assertEquals("WAV file", receiverSourceLabel(live, true, usb))
        assertEquals("RSP1A", receiverSourceLabel(replay.copy(running = false), false, usb))
    }
}
