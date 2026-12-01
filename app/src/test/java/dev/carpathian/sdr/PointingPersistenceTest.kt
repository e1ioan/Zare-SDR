package dev.carpathian.sdr

import dev.carpathian.sdr.core.satellite.Observer
import dev.carpathian.sdr.core.satellite.pointing.*
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PointingPersistenceTest {
    @Test
    fun persistenceBackupResetAndDifferentPhoneConfirmation() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "pointing-${UUID.randomUUID()}"
        val r = SatelliteRepository(context, storageName = name)
        r.load()
        val binding = pointingDeviceBinding(context)
        val cal =
            PointingCalibration(
                headingDegrees = 12.0,
                pitchDegrees = 3.0,
                sourceId = "Moon",
                sourceName = "Moon",
                timeUtc = "2026-11-17T18:00:00Z",
                observer = Observer(41.0, -8.0),
                deviceBinding = binding,
            )
        val settings = PointingSettings(cal, 18.0, true)
        r.pointing(settings)
        val saved = SatelliteRepository(context, storageName = name)
        saved.load()
        assertEquals(settings, saved.state.value.pointing)
        val backup = r.backup()
        assertEquals(settings, SatelliteBackup.decode(backup).pointing)
        assertFalse(BackupPreferences.snapshot(context).containsKey("pointing-local-binding-v1"))
        val another = SatelliteRepository(context, storageName = "other-${UUID.randomUUID()}")
        another.load()
        another.restoreBackup(backup)
        val transferred = another.state.value.pointing!!.calibration!!
        assertFalse(transferred.confirmedOn("different-phone"))
        assertTrue(transferred.confirmedOn(binding))
        assertTrue(
            transferred.copy(deviceBinding = "different-phone").confirmedOn("different-phone")
        )
        r.updatePointing { it.copy(calibration = null) }
        assertNull(r.state.value.pointing!!.calibration)
        assertEquals(18.0, r.state.value.pointing!!.thresholdDegrees, 0.0)
    }

    @Test
    fun rejectedMeasurementPreservesCalibrationAndCommands() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val r = SatelliteRepository(context, storageName = "pointing-${UUID.randomUUID()}")
        r.load()
        val original =
            PointingCalibration(
                sourceId = "landmark",
                sourceName = "Map landmark",
                headingDegrees = 15.0,
            )
        r.pointing(PointingSettings(original))
        val radio = RadioService.radio.state.value
        val tracking = RadioService.satellites.state.value
        assertTrue(
            runCatching {
                    r.commitPointingCalibration(
                        CalibrationMeasurement(0.0, 0.0, "Too much movement"),
                        PointingCalibration(),
                    )
                }
                .isFailure
        )
        assertEquals(original, r.state.value.pointing!!.calibration)
        assertEquals(radio, RadioService.radio.state.value)
        assertEquals(tracking, RadioService.satellites.state.value)
        r.commitPointingCalibration(
            CalibrationMeasurement(1.0, 2.0),
            PointingCalibration(sourceId = "Moon", sourceName = "Moon"),
        )
        assertEquals(1.0, r.state.value.pointing!!.calibration!!.headingDegrees, 0.0)
        assertEquals(radio, RadioService.radio.state.value)
        assertEquals(tracking, RadioService.satellites.state.value)
    }
}
