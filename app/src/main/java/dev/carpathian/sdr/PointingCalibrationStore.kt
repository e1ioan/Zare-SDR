package dev.carpathian.sdr

import dev.carpathian.sdr.core.satellite.pointing.*

internal fun PointingCalibration.confirmedOn(binding: String?): Boolean =
    binding != null && deviceBinding.isNotBlank() && deviceBinding == binding

/** Failed observations never reach disk and never replace a previously valid calibration. */
internal suspend fun SatelliteRepository.commitPointingCalibration(
    measurement: CalibrationMeasurement,
    metadata: PointingCalibration,
) {
    check(measurement.problem == null) { measurement.problem.orEmpty() }
    val saved =
        metadata.copy(headingDegrees = measurement.heading, pitchDegrees = measurement.pitch)
    updatePointing { it.copy(calibration = saved) }
}
