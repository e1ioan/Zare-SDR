package dev.carpathian.sdr.core.decoders.ism

import dev.carpathian.sdr.core.decoders.IqClock

data class SensorField<T>(val value: T, val source: IqClock, val sample: Long)

/** Same identity for retained sensor state and individual packet rows. */
fun IsmEvent.Reading.sensorKey(): String {
    val band = if (source.hardwareCenterHz >= 863000000L) "868" else "433"
    val r = reading
    return "${source.sourceId}:$band:${r.family}:${r.model}:${r.deviceId}:${r.channel}" +
        (r.sensorType?.let { ":$it" } ?: "")
}

/** Presentation-only; filtering never changes decoder admission or retained history. */
enum class IsmSensorFilterMode {
    ALL,
    ONLY,
    EXCLUDE;

    fun matches(selected: String?, key: String): Boolean =
        when (this) {
            ALL -> true
            ONLY -> selected == null || key == selected
            EXCLUDE -> selected == null || key != selected
        }
}

data class IsmSensor(
    val key: String,
    val model: String,
    val deviceId: Int,
    val channel: Int?,
    val lastHeard: SensorField<Unit>,
    val temperatureCelsius: SensorField<Double>?,
    val humidityPercent: SensorField<Int>? = null,
    val batteryOk: SensorField<Boolean>? = null,
    val integrity: IsmIntegrity,
    val observations: Long = 1,
    val history: List<SensorField<Double>> = emptyList(),
    val windAverageMps: SensorField<Double>? = null,
    val windGustMps: SensorField<Double>? = null,
    val windDirectionDegrees: SensorField<Double>? = null,
    val rainTotalMm: SensorField<Double>? = null,
    val rainRateMmPerHour: SensorField<Double>? = null,
    val pressureHpa: SensorField<Double>? = null,
    val soilMoisturePercent: SensorField<Int>? = null,
    val batteryVolts: SensorField<Double>? = null,
    val channelCenterHz: Long? = null,
) {
    val displayId: String
        get() = ismDisplayId(model, deviceId)
}

/**
 * Readings have no geographic position. Namespaced finite state, not a map. Short device IDs can
 * collide/change on battery reset; this is not identity authentication. Unknown humidity/battery
 * never refresh their last-valid age.
 */
class IsmSensorTable(private val capacity: Int = 256, private val historyLimit: Int = 64) {
    init {
        require(capacity in 1..1024 && historyLimit in 0..512)
    }

    private val sensors = LinkedHashMap<String, IsmSensor>()
    private var source: IqClock? = null
    private var last = -1L

    fun gap() {
        source = null
        last = -1
        sensors.replaceAll { _, s -> s.copy(history = emptyList()) }
    }

    fun clear() {
        sensors.clear()
        gap()
    }

    fun snapshot(): List<IsmSensor> = sensors.values.toList()

    fun accept(e: IsmEvent.Reading): IsmSensor? {
        if (source != e.source) {
            gap()
            source = e.source
        }
        if (e.observedSample < last) return null
        last = e.observedSample
        val r = e.reading
        val key = e.sensorKey()
        fun <T> field(value: T) = SensorField(value, e.source, e.observedSample)
        if (!sensors.containsKey(key) && sensors.size == capacity)
            sensors.remove(sensors.keys.first())
        val old = sensors[key]
        val temperature = r.temperatureCelsius?.let(::field)
        val priorTemperature = old?.temperatureCelsius
        val history =
            if (
                priorTemperature?.source == e.source &&
                    e.observedSample - priorTemperature.sample <= 300L * e.source.sampleRate
            )
                old?.history ?: emptyList()
            else emptyList()
        val s =
            IsmSensor(
                key,
                r.model,
                r.deviceId,
                r.channel,
                field(Unit),
                temperature ?: priorTemperature,
                r.humidityPercent?.let(::field) ?: old?.humidityPercent,
                r.batteryOk?.let(::field) ?: old?.batteryOk,
                r.integrity,
                if (old == null) 1 else (old.observations + 1).coerceAtMost(Long.MAX_VALUE / 2),
                if (historyLimit == 0) emptyList()
                else if (temperature == null) history
                else (history + temperature).takeLast(historyLimit),
                r.windAverageMps?.let(::field) ?: old?.windAverageMps,
                r.windGustMps?.let(::field) ?: old?.windGustMps,
                r.windDirectionDegrees?.let(::field) ?: old?.windDirectionDegrees,
                r.rainTotalMm?.let(::field) ?: old?.rainTotalMm,
                r.rainRateMmPerHour?.let(::field) ?: old?.rainRateMmPerHour,
                r.pressureHpa?.let(::field) ?: old?.pressureHpa,
                r.soilMoisturePercent?.let(::field) ?: old?.soilMoisturePercent,
                r.batteryVolts?.let(::field) ?: old?.batteryVolts,
                r.channelCenterHz,
            )
        sensors.remove(key)
        sensors[key] = s
        return s
    }
}
