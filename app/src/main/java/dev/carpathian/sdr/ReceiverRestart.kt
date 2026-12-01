package dev.carpathian.sdr

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/** Wait outside the service start path so the previous receiver can finish closing. */
internal fun launchAfterReceiverClose(
    scope: CoroutineScope,
    current: () -> Boolean,
    closed: () -> Boolean,
    launch: () -> Unit,
    timeout: () -> Unit,
) = scope.launch {
    // Channel recall applies decoder selection and its saved key in the caller's turn.
    yield()
    val completed =
        withTimeoutOrNull(4_000) {
            while (current() && !closed()) delay(25)
            true
        }
    if (!current()) return@launch
    if (completed == true) launch() else timeout()
}
