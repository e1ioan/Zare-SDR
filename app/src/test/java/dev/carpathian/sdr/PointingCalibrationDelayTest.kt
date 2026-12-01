package dev.carpathian.sdr

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class PointingCalibrationDelayTest {
    @Test
    fun threeAndFiveSecondCountdownFinishBeforeMeasurementStarts() = runBlocking {
        for (seconds in listOf(3, 5)) {
            val ticks = mutableListOf<Int?>()
            var measured = false
            val start = System.nanoTime()
            awaitPointingCalibrationDelay(seconds) {
                assertFalse(measured)
                ticks.add(it)
            }
            measured = true
            assertTrue(measured)
            assertTrue(System.nanoTime() - start >= seconds * 1_000_000_000L)
            assertEquals((seconds downTo 1).map { it as Int? } + listOf(null), ticks)
        }
    }

    @Test
    fun cancellationClearsCountdownAndNeverBeginsMeasurement() = runBlocking {
        val ticks = mutableListOf<Int?>()
        var measured = false
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) {
                awaitPointingCalibrationDelay(5) { ticks.add(it) }
                measured = true
            }
        assertEquals(listOf(5), ticks)
        job.cancelAndJoin()
        assertEquals(listOf(5, null), ticks)
        assertFalse(measured)
    }

    @Test
    fun nowHasNoCountdownAndInvalidDelayIsRejected() = runBlocking {
        val ticks = mutableListOf<Int?>()
        awaitPointingCalibrationDelay(0) { ticks.add(it) }
        assertEquals(listOf<Int?>(null), ticks)
        try {
            awaitPointingCalibrationDelay(4) {}
            fail("Unsupported delay")
        } catch (expected: IllegalArgumentException) {}
    }

    @Test
    fun completionFollowsSuccessfulTimedSaveExactlyOnce() = runBlocking {
        val events = mutableListOf<String>()
        val buzz = {
            events.add("buzz")
            Unit
        }
        for (seconds in listOf(3, 5, 0)) {
            events.clear()
            savePointingCalibration(seconds, { true }, buzz) { events.add("saved") }
            assertEquals(if (seconds > 0) listOf("saved", "buzz") else listOf("saved"), events)
        }
        events.clear()
        runCatching { savePointingCalibration(5, { true }, buzz) { error("write failed") } }
        savePointingCalibration(5, { false }, buzz) {}
        assertTrue(events.isEmpty())
    }
}
