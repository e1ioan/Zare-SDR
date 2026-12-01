package dev.carpathian.sdr

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@Composable
internal fun SatelliteSettings(
    data: SatelliteData,
    blocked: String?,
    alertStatus: String,
    reminderFailure: String?,
    noticeAllowed: Boolean,
    exactAllowed: Boolean,
    onObserver: () -> Unit,
    onAutoUpdate: (Boolean) -> Unit,
    onResumeDownloads: () -> Unit,
    onNotifications: () -> Unit,
) {
    val context = LocalContext.current
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Observer & predictions", style = MaterialTheme.typography.titleLarge)
        Text(
            data.observer?.let {
                "%.4f°, %.4f° · %.0f m WGS84".format(it.latitude, it.longitude, it.altitudeM)
            } ?: "Observer not set"
        )
        Text("Minimum ${data.minimumElevation}° · horizon ${data.predictionHours} h")
        TextButton(onClick = onObserver) { Text("Edit observer / minimum / horizon") }
        HorizontalDivider()
        Text("Orbital downloads", style = MaterialTheme.typography.titleMedium)
        Row {
            Checkbox(data.autoUpdate, onAutoUpdate)
            Text("Automatic updates", Modifier.padding(top = 12.dp))
        }
        Text(data.status)
        blocked?.let {
            Text("Downloads paused: $it")
            TextButton(onClick = onResumeDownloads) { Text("Resume downloads") }
        }
        HorizontalDivider()
        Text("Pass notifications", style = MaterialTheme.typography.titleMedium)
        Text(alertStatus)
        reminderFailure?.let { details ->
            TextButton(
                onClick = {
                    context
                        .getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(
                            android.content.ClipData.newPlainText(
                                "Satellite reminder error",
                                details,
                            )
                        )
                }
            ) {
                Text("Copy reminder error")
            }
        }
        TextButton(onClick = onNotifications) {
            Text(if (noticeAllowed) "Notification permission granted" else "Allow notifications")
        }
        if (Build.VERSION.SDK_INT >= 31 && !exactAllowed)
            TextButton(
                onClick = {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:${context.packageName}"),
                        )
                    )
                }
            ) {
                Text("Allow exact alarms")
            }
        TextButton(
            onClick = {
                context.startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                )
            }
        ) {
            Text("Android notification settings")
        }
        Text(
            "Choose defaults in satellite detail, or override one pass with its bell. Alerts never tune or start the receiver.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
