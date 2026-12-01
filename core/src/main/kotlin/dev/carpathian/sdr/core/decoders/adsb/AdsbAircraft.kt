package dev.carpathian.sdr.core.decoders.adsb

import dev.carpathian.sdr.core.decoders.IqClock

/**
 * Each field carries its own original source clock; later identity/velocity does not refresh a
 * position. State is independent of finite raw-history eviction.
 */
data class AircraftField<T>(val value: T, val source: IqClock, val sample: Long)

data class AircraftPosition(val latitude: Double, val longitude: Double)

data class Aircraft(
    val icao: String,
    val lastHeard: AircraftField<Unit>,
    val callsign: AircraftField<String?>? = null,
    val altitude: AircraftField<Altitude?>? = null,
    val barometricAltitudeFeet: AircraftField<Int?>? = null,
    val gnssAltitudeMetres: AircraftField<Int?>? = null,
    val velocity: AircraftField<AdsbReport.Velocity>? = null,
    val squawk: AircraftField<String?>? = null,
    val position: AircraftField<AircraftPosition>? = null,
    val trail: List<AircraftField<AircraftPosition>> = emptyList(),
)

class AdsbAircraftTable(private val capacity: Int = 512, private val trailLimit: Int = 64) {
    init {
        require(capacity in 1..4096 && trailLimit in 0..512)
    }

    private data class PairState(
        var even: AdsbEvent.Frame? = null,
        var odd: AdsbEvent.Frame? = null,
    )

    private val aircraft = LinkedHashMap<String, Aircraft>()
    private val pairs = HashMap<String, PairState>()
    private var source: IqClock? = null
    private var latest = -1L

    /** Retains visible stale objects, breaks trails and discards CPR across gaps. */
    fun gap() {
        pairs.clear()
        source = null
        latest = -1
        aircraft.replaceAll { _, a -> a.copy(trail = emptyList()) }
    }

    fun snapshot(): List<Aircraft> = aircraft.values.toList()

    fun clear() {
        aircraft.clear()
        gap()
    }

    fun accept(event: AdsbEvent.Frame): Aircraft? {
        if (source != event.source) {
            gap()
            source = event.source
        }
        if (event.observedSample < latest) return null
        latest = event.observedSample
        val id = event.decoded.icao
        val tick = event.observedSample
        var a = aircraft[id] ?: Aircraft(id, AircraftField(Unit, event.source, tick))
        a = a.copy(lastHeard = AircraftField(Unit, event.source, tick))
        fun <T> field(value: T) = AircraftField(value, event.source, tick)
        when (val r = event.decoded.report) {
            is AdsbReport.Identity -> a = a.copy(callsign = field(r.callsign))
            is AdsbReport.Velocity -> a = a.copy(velocity = field(r))
            is AdsbReport.Surveillance -> {
                if (event.decoded.frame.df in listOf(0, 4, 16, 20))
                    a =
                        a.copy(
                            altitude = field(r.altitude),
                            barometricAltitudeFeet = field(r.altitude?.value),
                        )
                if (event.decoded.frame.df in listOf(5, 21)) a = a.copy(squawk = field(r.squawk))
            }
            is AdsbReport.Airborne -> {
                a =
                    if (r.cpr.geometric)
                        a.copy(
                            altitude = field(r.altitude),
                            gnssAltitudeMetres = field(r.altitude?.value),
                        )
                    else
                        a.copy(
                            altitude = field(r.altitude),
                            barometricAltitudeFeet = field(r.altitude?.value),
                        )
                // Separate CPR caches for geometric/barometric reports.
                val p = pairs.getOrPut(id + ":" + r.cpr.geometric) { PairState() }
                if (r.cpr.odd) p.odd = event else p.even = event
                val e = p.even
                val o = p.odd
                if (
                    e != null &&
                        o != null &&
                        kotlin.math.abs(e.observedSample - o.observedSample) <=
                            10L * event.source.sampleRate
                ) {
                    val pos =
                        GlobalCpr.position(
                            (e.decoded.report as AdsbReport.Airborne).cpr,
                            (o.decoded.report as AdsbReport.Airborne).cpr,
                            o.observedSample > e.observedSample,
                        )
                    if (pos != null) {
                        val f = field(AircraftPosition(pos.first, pos.second))
                        val oldTrail =
                            if (
                                a.position?.source == event.source &&
                                    tick - a.position.sample <= 60L * event.source.sampleRate
                            )
                                a.trail
                            else emptyList()
                        a =
                            a.copy(
                                position = f,
                                trail =
                                    if (trailLimit == 0) emptyList()
                                    else (oldTrail + f).takeLast(trailLimit),
                            )
                    }
                }
            }
            is AdsbReport.Unsupported -> Unit
        }
        if (!aircraft.containsKey(id) && aircraft.size == capacity) {
            val victim = aircraft.keys.first()
            aircraft.remove(victim)
            pairs.remove(victim + ":true")
            pairs.remove(victim + ":false")
        }
        aircraft.remove(id)
        aircraft[id] = a
        return a
    }
}
