package dev.carpathian.sdr

import android.content.Context
import androidx.core.content.edit

internal object RdsPreference {
    private const val KEY = "rdsEnabledV1"

    fun restore(context: Context, coordinator: RdsCoordinator) {
        coordinator.restorePreference(
            context.getSharedPreferences("radio", Context.MODE_PRIVATE).getBoolean(KEY, false)
        )
    }

    fun set(context: Context, coordinator: RdsCoordinator, enabled: Boolean) {
        context.getSharedPreferences("radio", Context.MODE_PRIVATE).edit {
            putBoolean(KEY, enabled)
        }
        coordinator.setEnabled(enabled)
    }
}
