package dev.carpathian.sdr

import android.app.PendingIntent
import android.content.*
import android.hardware.usb.*
import android.os.Build
import dev.carpathian.sdr.devices.DeviceRegistry

internal data class UsbInventory(
    val receiverLabel: String = "No USB receiver",
    val description: String = "No USB device detected",
)

/** Android may withhold descriptor strings before the user grants USB access. */
internal fun UsbDevice.productLabel(): String? =
    try {
        productName?.filterNot(Char::isISOControl)?.trim()?.take(96)?.takeIf { it.isNotEmpty() }
    } catch (_: SecurityException) {
        null
    }

/**
 * Detection/permission probe only. The external driver owns the USB connection and must obtain its
 * OWN per-app grant. Never claim or open its interface here.
 */
class UsbDiscovery(
    private val context: Context,
    private val changed: () -> Unit,
    private val event: (String, Boolean) -> Unit,
) {
    private val manager = context.getSystemService(UsbManager::class.java)
    private val action = "${context.packageName}.USB_PERMISSION"
    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    action ->
                        event(
                            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
                                "USB permission granted to this app; driver requests its own grant"
                            else "USB permission denied",
                            false,
                        )
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> event("USB device detached", true)
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> event("USB device attached", false)
                }
                changed()
            }
        }

    fun register() {
        val filter =
            IntentFilter(action).apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
        if (Build.VERSION.SDK_INT >= 33)
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(receiver, filter)
    }

    fun unregister() = context.unregisterReceiver(receiver)

    fun devices(): List<UsbDevice> = manager.deviceList.values.sortedBy { it.deviceName }

    fun candidates() =
        devices().filter(DeviceRegistry::supportsExternalDriver)

    internal fun diagnosticInventory(): String =
        devices()
            .joinToString("; ") {
                "${it.deviceName} id=${it.deviceId} %04X:%04X permission=${manager.hasPermission(it)}"
                    .format(it.vendorId, it.productId)
            }
            .ifEmpty { "none" }

    internal fun inventory(): UsbInventory {
        val attached = devices()
        if (attached.isEmpty()) return UsbInventory()
        val receivers = attached.mapNotNull { DeviceRegistry.capabilities(it)?.name }
        return UsbInventory(
            receiverLabel = receivers.joinToString(" + ").ifEmpty { "No USB receiver" },
            description = attached.joinToString("\n") {
                "%04X:%04X %s · detected".format(it.vendorId, it.productId, it.productLabel() ?: "USB device")
            },
        )
    }

    fun requestPermission() {
        val found = candidates()
        if (found.size != 1) {
            event("Connect exactly one RTL2832U (0BDA:2832/2838); detected ${found.size}", false)
            return
        }
        manager.requestPermission(
            found.single(),
            PendingIntent.getBroadcast(
                context,
                0,
                Intent(action).setPackage(context.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
    }
}
