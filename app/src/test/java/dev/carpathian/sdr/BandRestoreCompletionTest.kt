package dev.carpathian.sdr

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import dev.carpathian.sdr.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [28], manifest = org.robolectric.annotation.Config.NONE)
class BandRestoreCompletionTest {
    private class EmptyApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) {}

        override fun insertBottomUp(index: Int, instance: Unit) {}

        override fun remove(index: Int, count: Int) {}

        override fun move(from: Int, to: Int, count: Int) {}

        override fun onClear() {}
    }

    @Test
    fun completedRequestReleasesGateEvenWhenCompletionBooleanNeverChanges() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner =
            launch(clock, start = CoroutineStart.UNDISPATCHED) {
                recomposer.runRecomposeAndApplyChanges()
            }
        val composition = Composition(EmptyApplier(), recomposer)
        var target by mutableStateOf<StationPreset?>(null)
        var completed = 0
        var desired = 0L
        composition.setContent {
            BandRestoreCompletion(
                target,
                true,
                false,
                true,
                onComplete = {
                    completed++
                    desired = it.radio.frequencyHz
                    target = null
                },
                onAbandon = { fail("Completed live request abandoned") },
            )
        }
        suspend fun settle() {
            repeat(10) {
                Snapshot.sendApplyNotifications()
                yield()
                clock.sendFrame(System.nanoTime())
                yield()
            }
        }
        settle()
        val preset =
            StationPreset(
                "fm",
                "FM",
                RadioConfig(100000000),
                ReceiverSettings(),
                1f,
                false,
                1f,
                -90f,
                true,
                100000,
                false,
            )
        target = preset
        settle()
        assertNull(target)
        assertEquals(1, completed)
        assertEquals(100000000L, desired)
        target = preset.copy(radio = RadioConfig(101000000))
        settle()
        assertNull(target)
        assertEquals(2, completed)
        assertEquals(101000000L, desired)
        composition.dispose()
        recomposer.close()
        runner.join()
    }
}
