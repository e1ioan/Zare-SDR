package dev.carpathian.sdr

import android.content.*
import android.os.BatteryManager
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner

internal data class PhoneBattery(val percent: Int?, val charging: Boolean) {
    companion object {
        fun reading(level: Int, scale: Int, status: Int) =
            PhoneBattery(
                if (scale > 0 && level in 0..scale) (level.toLong() * 100 / scale).toInt()
                else null,
                status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL,
            )
    }
}

/** Sticky system notifications while STARTED only; no timer, service or permission. */
@Composable
internal fun PhoneBatteryIndicator(room: Boolean) {
    if (!room || !LocalReceiverAppearance.current.battery) return
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var reading by remember { mutableStateOf(PhoneBattery(null, false)) }
    DisposableEffect(context, lifecycle) {
        var registered = false
        fun update(intent: Intent?) {
            reading =
                PhoneBattery.reading(
                    intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1,
                    intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1,
                    intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1,
                )
        }
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) = update(intent)
            }
        fun stop() {
            if (registered) {
                context.unregisterReceiver(receiver)
                registered = false
            }
        }
        fun start() {
            if (!registered) {
                val sticky =
                    ContextCompat.registerReceiver(
                        context,
                        receiver,
                        IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                        ContextCompat.RECEIVER_NOT_EXPORTED,
                    )
                registered = true
                update(sticky)
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> start()
                Lifecycle.Event.ON_STOP,
                Lifecycle.Event.ON_DESTROY -> stop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) start()
        onDispose {
            lifecycle.removeObserver(observer)
            stop()
        }
    }
    val text = reading.percent?.let { "$it%" } ?: "—"
    Text(
        (if (reading.charging) "⚡" else "") + text,
        fontSize = 11.sp,
        modifier =
            Modifier.semantics {
                contentDescription =
                    "Phone battery $text${if (reading.charging) ", charging" else ""}"
            },
    )
}
