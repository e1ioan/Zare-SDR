package dev.carpathian.sdr

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat

/** Both Android's media session and the notification body use this destination. */
internal object PlaybackNotice {
    const val DESTINATION = "openDestination"

    fun intent(context: Context, filePlayback: Boolean) =
        Intent(context, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(DESTINATION, if (filePlayback) "Library" else "Radio")

    fun open(context: Context, filePlayback: Boolean): PendingIntent =
        PendingIntent.getActivity(
            context,
            if (filePlayback) 3 else 0,
            intent(context, filePlayback),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    fun blocked(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return true
        return context
            .getSystemService(NotificationManager::class.java)
            .getNotificationChannel("receiver")
            ?.importance == NotificationManager.IMPORTANCE_NONE
    }

    fun settings(context: Context): Intent {
        val channel =
            context
                .getSystemService(NotificationManager::class.java)
                .getNotificationChannel("receiver")
        return if (channel?.importance == NotificationManager.IMPORTANCE_NONE)
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, "receiver")
        else
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    }
}
