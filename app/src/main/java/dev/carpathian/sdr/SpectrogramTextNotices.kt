package dev.carpathian.sdr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

internal object SpectrogramTextNotices : DefaultLifecycleObserver {
    override fun onStart(owner: LifecycleOwner) {
        visible = true
    }

    override fun onStop(owner: LifecycleOwner) {
        visible = false
    }

    private const val CHANNEL = "spectrogram_text"
    private const val ACTION = "dev.carpathian.sdr.VIEW_SPECTROGRAM_TEXT"
    private val foreground = MutableStateFlow(false)
    var visible: Boolean
        get() = foreground.value
        set(value) {
            foreground.value = value
        }

    fun accept(monitor: SpectrogramTextMonitor, intent: Intent) {
        if (intent.action != ACTION) return
        val id = intent.data?.lastPathSegment ?: return
        monitor.openNamed(id)
        // Rotation must not reopen a dismissed clip.
        intent.action = Intent.ACTION_MAIN
        intent.data = null
    }

    fun observe(context: Context, scope: CoroutineScope, monitor: SpectrogramTextMonitor) {
        val manager = context.getSystemService(NotificationManager::class.java)
        scope.launch {
            var previous = monitor.ui.value.pending.map { it.file.name }.toSet()
            val posted =
                manager.activeNotifications
                    .filter { it.notification.channelId == CHANNEL }
                    .mapNotNull { it.tag }
                    .toMutableSet()
            monitor.ui
                .combine(foreground) { state, shown -> state to shown }
                .collect { (state, shown) ->
                    val pending = state.pending.map { it.file.name }.toSet()
                    // A capture has one presentation when the Activity comes to the front.
                    val cancel = if (shown) posted.toList() else posted - pending
                    for (id in cancel) {
                        manager.cancel(id, 1)
                        posted.remove(id)
                    }
                    if (!shown && manager.areNotificationsEnabled()) {
                        for (clip in state.pending) {
                            val id = clip.file.name
                            if (id in previous) continue
                            manager.createNotificationChannel(
                                NotificationChannel(
                                        CHANNEL,
                                        "Spectrogram text",
                                        NotificationManager.IMPORTANCE_LOW,
                                    )
                                    .apply { setSound(null, null) }
                            )
                            val intent =
                                Intent(context, MainActivity::class.java)
                                    .setAction(ACTION)
                                    .setData(
                                        Uri.Builder()
                                            .scheme("zare-spectrogram")
                                            .authority("capture")
                                            .appendPath(id)
                                            .build()
                                    )
                                    .addFlags(
                                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    )
                            val open =
                                PendingIntent.getActivity(
                                    context,
                                    0,
                                    intent,
                                    PendingIntent.FLAG_IMMUTABLE,
                                )
                            val notice =
                                Notification.Builder(context, CHANNEL)
                                    .setSmallIcon(R.drawable.ic_stat_sdr)
                                    .setContentTitle("Possible spectrogram text")
                                    .setContentText(
                                        "View the message on %.6f MHz"
                                            .format(Locale.US, clip.hz / 1e6)
                                    )
                                    .setContentIntent(open)
                                    .setAutoCancel(true)
                                    .setOnlyAlertOnce(true)
                                    .build()
                            try {
                                manager.notify(id, 1, notice)
                                posted.add(id)
                            } catch (_: SecurityException) {
                                // The in-app alert remains available when notification access
                                // changes.
                            }
                        }
                    }
                    previous = pending
                }
        }
    }
}
