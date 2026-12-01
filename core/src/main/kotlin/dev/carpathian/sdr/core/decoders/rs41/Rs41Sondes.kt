package dev.carpathian.sdr.core.decoders.rs41

import dev.carpathian.sdr.core.decoders.ReceivedClock

data class SondeField<T>(val value: T, val source: ReceivedClock, val sample: Long)

data class Rs41Sonde(
    val serial: String,
    val lastHeard: SondeField<Int>,
    val position: SondeField<Rs41Position>? = null,
    val gpsTime: SondeField<Rs41GpsTime>? = null,
    val batteryVolts: SondeField<Double?>? = null,
    val trail: List<SondeField<Rs41Position>> = emptyList(),
    val calibrationFragments: Int = 0,
)

/**
 * Bounded state, independent of UI raw history. Calibration is retained only as original
 * CRC-checked bytes; no uncalibrated PTU values are invented.
 */
class Rs41SondeTable(private val capacity: Int = 64, private val trailLimit: Int = 128) {
    init {
        require(capacity in 1..512 && trailLimit in 0..1024)
    }

    private val state = LinkedHashMap<String, Rs41Sonde>()
    private val calibration = HashMap<String, Array<ByteArray?>>()
    private var source: ReceivedClock? = null
    private var last = -1L

    fun gap() {
        source = null
        last = -1
        state.replaceAll { _, s -> s.copy(trail = emptyList()) }
    }

    fun clear() {
        state.clear()
        calibration.clear()
        gap()
    }

    fun snapshot(): List<Rs41Sonde> = state.values.toList()

    fun calibrationFragment(serial: String, index: Int): ByteArray? {
        require(index in 0..50)
        return calibration[serial]?.get(index)?.copyOf()
    }

    fun accept(e: Rs41Event.Frame): Rs41Sonde? {
        if (source != e.source) {
            gap()
            source = e.source
        }
        if (e.observedSample < last) return null
        last = e.observedSample
        val f = e.frame
        val id = f.serial
        if (!state.containsKey(id) && state.size == capacity) {
            val victim = state.keys.first()
            state.remove(victim)
            calibration.remove(victim)
        }
        var s = state[id] ?: Rs41Sonde(id, SondeField(f.frameNumber, e.source, e.observedSample))
        val c = calibration.getOrPut(id) { arrayOfNulls(51) }
        val index = f.calibrationIndex
        if (index != null) {
            val data = f.copyCalibrationBytes()!!
            // A conflicting fragment invalidates this sonde's collected calibration.
            if (index != 50 && c[index] != null && !c[index]!!.contentEquals(data)) c.fill(null)
            c[index] = data
        }
        fun <T> field(value: T) = SondeField(value, e.source, e.observedSample)
        s =
            s.copy(
                lastHeard = field(f.frameNumber),
                batteryVolts = field(f.batteryVolts),
                calibrationFragments = c.count { it != null },
            )
        if (f.gpsTime != null) s = s.copy(gpsTime = field(f.gpsTime))
        if (f.position != null) {
            val p = field(f.position)
            val trail =
                if (
                    s.position?.source == e.source &&
                        e.observedSample - s.position.sample <= 30L * e.source.sampleRate
                )
                    s.trail
                else emptyList()
            s =
                s.copy(
                    position = p,
                    trail = if (trailLimit == 0) emptyList() else (trail + p).takeLast(trailLimit),
                )
        }
        state.remove(id)
        state[id] = s
        return s
    }
}
