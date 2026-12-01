package dev.carpathian.sdr

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** Presentation-scoped delay only; sample collection must begin after this returns. */
internal suspend fun awaitPointingCalibrationDelay(seconds: Int, tick: (Int?) -> Unit) {
    require(seconds in listOf(0, 3, 5))
    try {
        for (remaining in seconds downTo 1) {
            currentCoroutineContext().ensureActive()
            tick(remaining)
            delay(1_000)
        }
        currentCoroutineContext().ensureActive()
    } finally {
        tick(null)
    }
}

/** Run inline in the calibration job, before the caller changes scenes. */
internal suspend fun savePointingCalibration(
    delaySeconds: Int,
    isResumed: () -> Boolean,
    onComplete: () -> Unit,
    commit: suspend () -> Unit,
) {
    commit()
    currentCoroutineContext().ensureActive()
    if (delaySeconds > 0 && isResumed()) onComplete()
}
