package dev.carpathian.sdr

import android.app.PendingIntent
import android.content.*
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.carpathian.sdr.devices.DeviceRegistry
import dev.carpathian.sdr.rsp.UsbIdentity
import java.util.UUID

internal object BuiltInUsbPermission {
    private var pendingCancel: (() -> Unit)? = null

    fun cancel() {
        pendingCancel?.invoke()
    }

    fun request(
        context: Context,
        log: (String) -> Unit = {},
        expectedDevice: UsbDevice? = null,
        done: (dev.carpathian.sdr.core.SdrSource?, String?) -> Unit,
    ) {
        cancel()
        val app = context.applicationContext
        val manager = app.getSystemService(UsbManager::class.java)
        val devices = manager.deviceList.values.filter(DeviceRegistry::supports)
        if (devices.size != 1) {
            done(
                null,
                "Connect exactly one supported USB receiver (RTL2832U, RSP1A or RSP1B)",
            )
            return
        }
        val device = devices.single()
        if (
            expectedDevice != null &&
                (device != expectedDevice || !UsbIdentity.same(manager, expectedDevice))
        ) {
            done(null, "RSP USB device changed before permission. Press Start USB again.")
            return
        }
        fun source(): dev.carpathian.sdr.core.SdrSource =
            DeviceRegistry.create(app, device, log)
        if (manager.hasPermission(device)) {
            done(source(), null)
            return
        }
        val action = app.packageName + ".RTL_PERMISSION." + UUID.randomUUID()
        val handler = Handler(Looper.getMainLooper())
        var finished = false
        var permissionIntent: PendingIntent? = null
        lateinit var receiver: BroadcastReceiver
        lateinit var timeout: Runnable
        fun finish(granted: Boolean) {
            if (finished) return
            finished = true
            pendingCancel = null
            permissionIntent?.cancel()
            handler.removeCallbacks(timeout)
            app.unregisterReceiver(receiver)
            val valid = granted && UsbIdentity.same(manager, device)
            done(
                if (valid) source() else null,
                if (valid) null else "USB permission denied, timed out, or device detached",
            )
        }
        receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == action) finish(manager.hasPermission(device))
                }
            }
        timeout = Runnable { finish(false) }
        pendingCancel = { finish(false) }
        if (Build.VERSION.SDK_INT >= 33)
            app.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        else
            @Suppress("UnspecifiedRegisterReceiverFlag")
            app.registerReceiver(receiver, IntentFilter(action))
        handler.postDelayed(timeout, 60000)
        val intent =
            PendingIntent.getBroadcast(
                app,
                0,
                Intent(action).setPackage(app.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        permissionIntent = intent
        try {
            manager.requestPermission(device, intent)
        } catch (e: Exception) {
            finish(false)
        }
    }
}
