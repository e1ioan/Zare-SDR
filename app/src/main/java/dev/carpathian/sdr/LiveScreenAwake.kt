package dev.carpathian.sdr

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Each visible window owns its own flag; a full-screen decoder can obscure the Activity window. */
internal class LiveScreenAwake(private val view: View, private val lifecycle: Lifecycle) :
    AutoCloseable, LifecycleEventObserver {
    private var live = false
    private var closed = false

    init {
        lifecycle.addObserver(this)
    }

    fun update(value: Boolean) {
        live = value
        apply()
    }

    private fun apply() {
        view.keepScreenOn =
            !closed && live && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) = apply()

    override fun close() {
        closed = true
        lifecycle.removeObserver(this)
        view.keepScreenOn = false
    }
}

@Composable
internal fun KeepScreenOnWhileLive() {
    val view = LocalView.current
    val owner = LocalLifecycleOwner.current
    val running = remember { RadioService.radio.state.map { it.running }.distinctUntilChanged() }
    val live by running.collectAsStateWithLifecycle(initialValue = false)
    DisposableEffect(view, owner, live) {
        val lease = LiveScreenAwake(view, owner.lifecycle)
        lease.update(live)
        onDispose { lease.close() }
    }
}
