package dev.carpathian.sdr

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*

internal const val RADIO_LOCK_HOLD_MS = 1000

/** Shared hold decision: a short/cancelled hold or an externally changed lock never toggles. */
internal class RadioLockHold {
    private var started: Long? = null
    private var initial = false

    fun begin(locked: Boolean, now: Long) {
        initial = locked
        started = now
    }

    fun cancel() {
        started = null
    }

    fun commit(locked: Boolean, now: Long): Boolean {
        val start = started ?: return false
        if (locked != initial || now - start < RADIO_LOCK_HOLD_MS) return false
        started = null
        return true
    }
}

@Composable
internal fun HoldRadioLock(
    locked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val change by rememberUpdatedState(onChange)
    val currentLocked by rememberUpdatedState(locked)
    val progress = remember { Animatable(0f) }
    val holdDecision = remember { RadioLockHold() }
    var confirm by remember { mutableStateOf<Boolean?>(null) }
    val view = LocalView.current
    val action = if (locked) "Unlock" else "Lock"
    Box(
        modifier
            .size(48.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = "$action radio controls"
                stateDescription =
                    if (locked) "Radio controls locked. Hold for one second to unlock."
                    else "Hold for one second to lock radio controls."
                role = Role.Button
                customActions =
                    listOf(
                        CustomAccessibilityAction("Confirm $action radio controls") {
                            confirm = !locked
                            true
                        }
                    )
            }
            .pointerInput(locked) {
                detectTapGestures(
                    onPress = {
                        coroutineScope {
                            val began = android.os.SystemClock.uptimeMillis()
                            holdDecision.begin(locked, began)
                            progress.snapTo(0f)
                            val hold = launch {
                                progress.animateTo(1f, tween(RADIO_LOCK_HOLD_MS))
                                // Animation duration scaling (including disabled animations) must
                                // never shorten the deliberate hold interval. Release still
                                // cancels.
                                delay(
                                    (RADIO_LOCK_HOLD_MS -
                                            (android.os.SystemClock.uptimeMillis() - began))
                                        .coerceAtLeast(0)
                                )
                                if (
                                    holdDecision.commit(
                                        currentLocked,
                                        android.os.SystemClock.uptimeMillis(),
                                    )
                                ) {
                                    view.performHapticFeedback(
                                        android.view.HapticFeedbackConstants.LONG_PRESS
                                    )
                                    change(!currentLocked)
                                }
                            }
                            try {
                                tryAwaitRelease()
                            } finally {
                                withContext(NonCancellable) {
                                    hold.cancelAndJoin()
                                    holdDecision.cancel()
                                    progress.snapTo(0f)
                                }
                            }
                        }
                    }
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        if (progress.value > 0f)
            CircularProgressIndicator(
                progress = { progress.value },
                modifier = Modifier.fillMaxSize(),
                strokeWidth = 2.dp,
            )
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                painterResource(if (locked) R.drawable.ic_lock else R.drawable.ic_lock_open),
                null,
                Modifier.size(24.dp),
            )
            Text("Hold", fontSize = 9.sp)
        }
    }
    confirm?.let { target ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("${if (target) "Lock" else "Unlock"} radio controls?") },
            text = {
                Text("Audio volume, mute, Stop and navigation remain available while locked.")
            },
            confirmButton = {
                LiveImageLayerAnchor()
                TextButton(
                    onClick = {
                        confirm = null
                        if (locked != target) change(target)
                    }
                ) {
                    Text("Confirm")
                }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}
