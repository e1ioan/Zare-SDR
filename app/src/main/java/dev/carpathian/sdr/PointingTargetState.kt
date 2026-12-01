package dev.carpathian.sdr

import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.carpathian.sdr.core.satellite.*
import dev.carpathian.sdr.core.satellite.pointing.*
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.*

internal data class PointingTrack(
    val target: PointingTarget? = null,
    val next: SatellitePass? = null,
    val problem: String? = null,
    val computedNanos: Long = 0,
)

@Composable
internal fun pointingResumed(): Boolean {
    val owner = LocalLifecycleOwner.current
    var resumed by
        remember(owner) {
            mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        }
    DisposableEffect(owner) {
        val event = LifecycleEventObserver { _, _ ->
            resumed = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        owner.lifecycle.addObserver(event)
        onDispose { owner.lifecycle.removeObserver(event) }
    }
    return resumed
}

@Composable
internal fun rememberPointingTrack(
    entry: SatelliteEntry?,
    data: SatelliteData,
    selected: SatellitePass?,
    selectedAos: String?,
    resumed: Boolean,
): PointingTrack {
    val state by
        produceState(
            PointingTrack(problem = "Loading pass…"),
            entry?.orbit,
            data.observer,
            data.minimumElevation,
            data.predictionHours,
            entry?.minimumElevation,
            selected,
            selectedAos,
            resumed,
        ) {
            if (!resumed) {
                value = PointingTrack(problem = "Pointing paused")
                return@produceState
            }
            val site =
                data.observer
                    ?: run {
                        value = PointingTrack(problem = "Set an observer in Satellite Settings")
                        return@produceState
                    }
            val elements =
                entry?.orbit
                    ?: run {
                        value = PointingTrack(problem = "Load orbital data for this satellite")
                        return@produceState
                    }
            val initial = Instant.now()
            val startNanos = SystemClock.elapsedRealtimeNanos()
            if (!ReferenceSky.supported(initial)) {
                value = PointingTrack(problem = "Check the phone clock (supported 2000–2050)")
                return@produceState
            }
            elements.tuningIssue(initial)?.let {
                value = PointingTrack(problem = it)
                return@produceState
            }
            val job = currentCoroutineContext()[Job]
            try {
                // This coroutine owns its propagator. Predictions, Doppler and the 1 Hz Live view
                // use others.
                val model = SatelliteOrbit(elements)
                val passes =
                    withContext(Dispatchers.Default) {
                        PassPrediction.predict(
                            model,
                            site,
                            initial,
                            data.predictionHours,
                            entry.effectiveElevation(data.minimumElevation),
                        ) {
                            job?.isActive == false
                        }
                    }
                val pass =
                    if (selectedAos != null) {
                        val aos = Instant.parse(selectedAos)
                        passes.firstOrNull {
                            kotlin.math.abs(
                                Duration.between(aos, it.horizonRise ?: initial).seconds
                            ) <= 900
                        } ?: selected?.takeIf { it.horizonRise == aos }
                    } else selected ?: passes.firstOrNull()
                if (pass == null) {
                    value = PointingTrack(problem = "No suitable pass in the forecast window")
                    return@produceState
                }
                val next =
                    passes.firstOrNull { p ->
                        p.horizonRise?.let { rise -> rise > (pass.horizonSet ?: initial) } == true
                    }
                while (isActive) {
                    val now = Instant.now()
                    val expected =
                        initial.plusNanos(SystemClock.elapsedRealtimeNanos() - startNanos)
                    if (kotlin.math.abs(Duration.between(expected, now).toMillis()) > 5000) {
                        value = PointingTrack(problem = "Phone clock changed; reopen pointing")
                        break
                    }
                    elements.tuningIssue(now)?.let {
                        value = PointingTrack(problem = it)
                        return@produceState
                    }
                    value =
                        withContext(Dispatchers.Default) {
                            PointingTrack(
                                targetForPass(now, pass) { t ->
                                    model.look(t, site).let { AzEl(it.azimuthDeg, it.elevationDeg) }
                                },
                                next,
                                computedNanos = SystemClock.elapsedRealtimeNanos(),
                            )
                        }
                    delay(200) // 5 Hz, visible/resumed only; no catch-up queue or service loop.
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                value = PointingTrack(problem = e.message ?: "Pointing target unavailable")
            }
        }
    return state
}
