package dev.carpathian.sdr

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BalloonAutoTest {
    @Test
    fun defaultAndExplicitModesSurviveRestartButLockDoesNot() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("radio", Context.MODE_PRIVATE)
        prefs.edit().remove("balloonProfileV1").commit()
        val host = BalloonHost().apply { initialize(app) }
        assertEquals(BalloonMode.AUTO, host.state.value.profile)
        for (mode in 0..3) {
            host.profile(mode)
            val next = BalloonHost().apply { initialize(app) }
            assertEquals(mode, next.state.value.profile)
            assertEquals(-1, next.state.value.detectedProfile)
            assertFalse(next.state.value.enabled)
        }
    }

    @Test
    fun autoRoundTripsInBackupAndInvalidModesAreRejected() {
        fun backup(mode: Int) =
            ConfigurationBackup(
                emptyList(),
                emptyList(),
                emptyList(),
                mapOf("balloonProfileV1" to mode),
                true,
            )
        for (mode in 0..3) {
            val decoded = BackupFormat.decode(BackupFormat.encode(backup(mode)))
            assertEquals(mode.toLong(), (decoded.radio["balloonProfileV1"] as Number).toLong())
        }
        for (mode in listOf(-1, 4)) assertTrue(
            runCatching { BackupFormat.encode(backup(mode)) }.isFailure
        )
        assertFalse(BackupFormat.supported("balloonDetectedProfile"))
    }

    @Test
    fun eligibilityExplainsExcludedCandidatesWithoutChangingInput() {
        assertEquals(7, BalloonMode.eligible(2_048_000, 2_048_000, 0))
        assertEquals(6, BalloonMode.eligible(1_024_000, 1_024_000, 0))
        assertEquals(4, BalloonMode.eligible(256_000, 256_000, 0))
        assertEquals(4, BalloonMode.eligible(2_000_000, 300_000, 0))
        assertEquals(0, BalloonMode.eligible(2_000_000, 300_000, 149_000))
        assertTrue(balloonAccepts(256_000, 256_000, 0, BalloonMode.AUTO))
        assertFalse(balloonAccepts(256_000, 256_000, 0, 0))
        assertTrue(BalloonMode.exclusions(4).contains("Wenet Classic"))
        assertTrue(BalloonMode.exclusions(4).contains("Wenet v2"))
        assertFalse(BalloonMode.exclusions(4).contains("Horus"))
        assertEquals("Searching", BalloonMode.status(0, false))
        assertEquals("Horus · locked", BalloonMode.status(2, true))
    }

    @Test
    fun staleDiscoveryAndDiagnosticsCannotOverwriteNewSource() {
        val host = BalloonHost()
        host.setEnabled(true)
        val first = host.ticket()
        host.updateCurrent(first, { true }) {
            it.copy(detectedProfile = 1, status = "Wenet v2 · locked")
        }
        host.beginSource("new-source")
        assertEquals(-1, host.state.value.detectedProfile)
        assertFalse(host.updateCurrent(first, { true }) { it.copy(detectedProfile = 2) })
        host.finalDiagnostics(first, LongArray(9) { 77 })
        assertTrue(host.state.value.workerStats.isEmpty())
        val current = host.ticket()
        host.setEnabled(false)
        host.finalDiagnostics(current, LongArray(9) { 12 })
        assertEquals(12L, host.state.value.workerStats.first())
        assertFalse(host.state.value.diagnosticsRunning)
        host.setEnabled(true)
        host.finalDiagnostics(current, LongArray(9) { 99 })
        assertTrue(host.state.value.workerStats.isEmpty())
        assertFalse(host.updateCurrent(current, { true }) { it.copy(detectedProfile = 0) })
    }
}
