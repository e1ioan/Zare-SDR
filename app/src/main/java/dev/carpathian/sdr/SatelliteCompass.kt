package dev.carpathian.sdr

import android.hardware.GeomagneticField
import android.hardware.SensorManager
import android.view.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import dev.carpathian.sdr.core.satellite.Observer

internal data class SatelliteHeading(
    val available: Boolean,
    val degrees: Double? = null,
    val reliable: Boolean = true,
)

internal fun satelliteCompassAxes(rotation: Int) =
    when (rotation) {
        Surface.ROTATION_90 -> SensorManager.AXIS_Y to SensorManager.AXIS_MINUS_X
        Surface.ROTATION_180 -> SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Y
        Surface.ROTATION_270 -> SensorManager.AXIS_MINUS_Y to SensorManager.AXIS_X
        else -> SensorManager.AXIS_X to SensorManager.AXIS_Y
    }

/** Uses the saved observer for true-north correction; no location permission or polling. */
@Composable
internal fun rememberSatelliteHeading(enabled: Boolean, observer: Observer?): SatelliteHeading {
    val view = LocalView.current
    val orientation = rememberSatelliteOrientation(enabled && observer != null)
    val filter = remember(enabled, observer) { SatelliteHeadingFilter() }
    val declination =
        remember(observer) {
            observer?.let { o ->
                GeomagneticField(
                        o.latitude.toFloat(),
                        o.longitude.toFloat(),
                        o.altitudeM.toFloat(),
                        System.currentTimeMillis(),
                    )
                    .declination
            } ?: 0f
        }
    val pose = orientation.pose.takeIf { enabled }
    val degrees =
        remember(pose, observer, view.display?.rotation) {
            pose?.let {
                val matrix = it.rotation.matrix.map(Double::toFloat).toFloatArray()
                val screen = FloatArray(9)
                val (x, y) = satelliteCompassAxes(view.display?.rotation ?: Surface.ROTATION_0)
                if (!SensorManager.remapCoordinateSystem(matrix, x, y, screen)) return@let null
                val angle = SensorManager.getOrientation(screen, FloatArray(3))[0]
                filter.update((Math.toDegrees(angle.toDouble()) + declination + 360) % 360)
            }
        }
    return SatelliteHeading(
        orientation.available,
        if (pose?.usable(android.os.SystemClock.elapsedRealtimeNanos()) == true) degrees else null,
        pose?.accuracy?.let { it >= 2 } ?: false,
    )
}
