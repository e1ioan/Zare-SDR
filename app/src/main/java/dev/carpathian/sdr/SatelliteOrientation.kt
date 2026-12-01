package dev.carpathian.sdr

import android.content.Context
import android.hardware.*
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.carpathian.sdr.core.satellite.pointing.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class SatelliteOrientation(
    val available: Boolean,
    val pose: PointingPose? = null,
    val headingAccuracyDegrees: Double? = null,
)

internal interface SatelliteOrientationBackend {
    val available: Boolean

    fun start(deliver: (SatelliteOrientation) -> Unit): Boolean

    fun stop()
}

/** One owner per satellite workspace; visible/resumed consumers share a single registration. */
internal class SatelliteOrientationOwner(private val backend: SatelliteOrientationBackend) {
    private val consumers = mutableSetOf<Any>()
    private var listening = false
    private var generation = 0L
    private val mutable = MutableStateFlow(SatelliteOrientation(backend.available))
    val state = mutable.asStateFlow()

    fun acquire(token: Any) {
        consumers.add(token)
        if (!listening && backend.available) {
            listening = true
            val epoch = ++generation
            if (!backend.start { if (listening && generation == epoch) mutable.value = it }) {
                listening = false
                mutable.value = SatelliteOrientation(false)
            }
        }
    }

    fun release(token: Any) {
        consumers.remove(token)
        if (consumers.isEmpty()) stop()
    }

    private fun stop() {
        generation++
        if (listening) {
            listening = false
            backend.stop()
        }
        mutable.value = SatelliteOrientation(backend.available)
    }

    fun close() {
        consumers.clear()
        stop()
    }
}

internal class AndroidSatelliteOrientation(context: Context) :
    SatelliteOrientationBackend, SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val sensor = manager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    override val available =
        sensor != null && manager?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) != null
    private var deliver: ((SatelliteOrientation) -> Unit)? = null
    private var last = SatelliteOrientation(available)
    private var eventAccuracy: Int? = null
    private var callbackAccuracy: Int? = null

    private fun logAccuracy(accuracy: Int, callback: Boolean) {
        val previous = if (callback) callbackAccuracy else eventAccuracy
        if (previous == accuracy) return
        if (callback) callbackAccuracy = accuracy else eventAccuracy = accuracy
        RadioService.radio.log(
            "POINTING rotation-vector accuracy=$accuracy source=${if (callback) "callback" else "event"} (medium=2 high=3)"
        )
    }

    override fun start(deliver: (SatelliteOrientation) -> Unit): Boolean {
        this.deliver = deliver
        eventAccuracy = null
        callbackAccuracy = null
        return available &&
            manager?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME) == true
    }

    override fun stop() {
        manager?.unregisterListener(this)
        deliver = null
        last = SatelliteOrientation(available)
    }

    override fun onSensorChanged(event: SensorEvent) {
        logAccuracy(event.accuracy, callback = false)
        val m = FloatArray(9)
        last =
            runCatching {
                    require(
                        event.values.size >= 3 &&
                            event.values.take(minOf(4, event.values.size)).all(Float::isFinite)
                    )
                    SensorManager.getRotationMatrixFromVector(m, event.values)
                    val rotation = Rotation(m.map(Float::toDouble)).checked()
                    SatelliteOrientation(
                        true,
                        PointingPose(rotation, event.timestamp, event.accuracy),
                        event.values
                            .getOrNull(4)
                            ?.takeIf { it >= 0 && it.isFinite() }
                            ?.let { Math.toDegrees(it.toDouble()) },
                    )
                }
                .getOrDefault(SatelliteOrientation(available))
        deliver?.invoke(last)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type != Sensor.TYPE_ROTATION_VECTOR) return
        logAccuracy(accuracy, callback = true)
        last = last.copy(pose = last.pose?.copy(accuracy = accuracy))
        deliver?.invoke(last)
    }
}

internal val LocalSatelliteOrientation =
    staticCompositionLocalOf<SatelliteOrientationOwner?> { null }

private object PhoneOrientation {
    private var owner: SatelliteOrientationOwner? = null

    @Synchronized
    fun get(context: Context): SatelliteOrientationOwner =
        owner
            ?: SatelliteOrientationOwner(AndroidSatelliteOrientation(context.applicationContext))
                .also { owner = it }
}

@Composable
internal fun pointingOrientationOwner(): SatelliteOrientationOwner =
    LocalSatelliteOrientation.current
        ?: PhoneOrientation.get(androidx.compose.ui.platform.LocalContext.current)

internal class SatelliteOrientationLease(
    private val source: SatelliteOrientationOwner,
    private val lifecycle: Lifecycle,
    private val enabled: Boolean,
) {
    private val token = Any()
    private var closed = false
    private val observer = LifecycleEventObserver { _, _ -> update() }

    init {
        lifecycle.addObserver(observer)
        update()
    }

    private fun update() {
        if (closed) return
        if (enabled && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            source.acquire(token)
        else source.release(token)
    }

    fun close() {
        closed = true
        lifecycle.removeObserver(observer)
        source.release(token)
    }
}

@Composable
internal fun rememberSatelliteOrientation(enabled: Boolean): SatelliteOrientation {
    val source = pointingOrientationOwner()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(source, lifecycle, enabled) {
        val lease = SatelliteOrientationLease(source, lifecycle, enabled)
        onDispose { lease.close() }
    }
    return source.state.collectAsStateWithLifecycle().value
}
