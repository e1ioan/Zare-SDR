package dev.carpathian.sdr.core.signalid

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.acars.*
import dev.carpathian.sdr.core.decoders.adsb.*
import dev.carpathian.sdr.core.decoders.ais.*
import dev.carpathian.sdr.core.decoders.aprs.*
import dev.carpathian.sdr.core.decoders.ism.*
import dev.carpathian.sdr.core.decoders.rds.*
import dev.carpathian.sdr.core.decoders.rs41.*
import kotlin.math.*

enum class Strength {
    SYNC,
    CONFIRMED,
}

data class SignalProof(
    val decoder: String,
    val name: String,
    val strength: Strength,
    val check: String,
    val count: Int,
    val firstSample: Long,
    val lastSample: Long,
    val rfHz: Long,
)

data class ProbePlan(
    val rate: Int,
    val center: Long,
    val target: Long,
    val bandwidth: Int,
    val selectedWidth: Int = TargetWidths.fallback(target, bandwidth),
    val spectrumOnly: Boolean = false,
) {
    fun fits(half: Int, at: Long = target) =
        abs(at - target) + half <= selectedWidth / 2L && abs(at - center) + half <= bandwidth / 2L

    val wideFeatures = selectedWidth > 40000

    fun allows(id: String, mode: DemodMode = DemodMode.NFM) =
        !spectrumOnly &&
            DecoderEligibility.match(id, DecoderSignal(center, target, rate, bandwidth, mode))
                .eligible

    // These parsers consume already centered, private channel samples. Keep the source
    // clock and original RF center in all events. Only the eligibility question is virtual.
    fun privateChannel(id: String, halfWidth: Int): Boolean =
        !spectrumOnly &&
            fits(halfWidth) &&
            DecoderEligibility.match(id, DecoderSignal(target, target, rate, rate, DemodMode.NFM))
                .eligible

    val adsb =
        abs(target - AdsbIqEngine.CENTER_HZ) <= 6000 &&
            fits(900000, AdsbIqEngine.CENTER_HZ) &&
            allows("ADSB")
    val adsbFilterDelay =
        if (
            adsb &&
                center == AdsbIqEngine.CENTER_HZ &&
                ProcessingRates.adsb(rate) == rate &&
                selectedWidth < rate
        )
            32
        else 0
    val aisLane =
        AisChannel.entries.firstOrNull {
            abs(target - it.frequencyHz) <= 5000 &&
                fits(9500, it.frequencyHz) &&
                AisIqEngine.acceptsPool(rate, center) &&
                allows("AIS")
        }
    val m17 = fits(4500) && allows("M17")
    val rds = fits(90000) && allows("RDS", DemodMode.WFM)
    val balloon = fits(8000) && allows("BALLOON")
    val weather = privateChannel("ISM", 165000)
    val framing = !spectrumOnly && selectedWidth >= 6250
    val flags =
        (if (adsb) 1 else 0) or
            (if (aisLane != null) 2 else 0) or
            (if (m17) 4 else 0) or
            (if (rds) 8 else 0) or
            (if (balloon) 16 else 0) or
            (if (weather) 32 else 0) or
            (if (framing) 64 else 0)
}

/**
 * One contiguous original-IQ segment. Production parsers are private and never reach decoder hosts.
 */
class SignalProbe(
    val plan: ProbePlan,
    val origin: Long,
    val delaySamples: Double,
    noiseModel: SignalNoiseModel,
) : AutoCloseable {
    private val proofs = linkedMapOf<String, SignalProof>()
    private val clock = IqClock("identify", origin.toString(), plan.rate, plan.center)
    private val pcmClock =
        PacketClock("identify", origin.toString(), 64000, plan.center, plan.target - plan.center)
    private val adsb = if (plan.adsb) AdsbIqEngine() else null
    private val ais = plan.aisLane?.let { AisIqEngine() }
    private val aisClock =
        plan.aisLane?.let { AisIqSource("identify", origin.toString(), plan.rate, plan.center) }
    val levels = Array(2) { BooleanArray(1025) }
    val offsets = IntArray(1025)
    private val batch = AisDemodulatedBatch(levels, arrayOf(offsets, offsets), IntArray(2))
    val recovered
        get() = batch.recovered

    private val aprs = if (plan.fits(5000) && plan.allows("APRS")) AprsEngine() else null
    private val acars =
        if (plan.fits(5000) && plan.allows("ACARS", DemodMode.AM)) AcarsEngine() else null
    private val m17 = if (plan.m17) M17Protocol(64000) else null
    private val rs41 =
        if (plan.privateChannel("RS41", 12000))
            Rs41Demodulator(64000) { frame, tick ->
                if (frame.blocks.any { it.type == 0x79 && it.crcValid })
                    note(
                        "RS41",
                        "RS41",
                        Strength.CONFIRMED,
                        "recognized STATUS block CRC-16",
                        sourceTick(tick),
                    )
            }
        else null
    private val sstv =
        if (plan.fits(5000) && plan.allows("SSTV"))
            dev.carpathian.sdr.core.decoders.robot36.SignalIdSstv { name, tick ->
                note(
                    "SSTV",
                    "SSTV · " + name,
                    Strength.SYNC,
                    "parity-checked VIS header and repeated mode-matched horizontal sync",
                    sourceTick(tick),
                )
            }
        else null
    private val pager =
        if (plan.fits(5000) && plan.allows("APRS"))
            PocsagSync { baud, a, b ->
                val check = "exact batch sync, 544-bit spacing and BCH/parity at " + baud + " bit/s"
                note("POCSAG", "POCSAG", Strength.SYNC, check, sourceTick(a))
                note("POCSAG", "POCSAG", Strength.SYNC, check, sourceTick(b))
            }
        else null
    private val ism =
        if (plan.privateChannel("ISM", 7500))
            IsmProbe { name, strength, check, tick ->
                note("ISM", name, strength, check, sourceTick(tick))
            }
        else null
    private val dmr =
        if (plan.fits(5500) && plan.allows("DMR"))
            DmrSync(
                { tick ->
                    note(
                        "DMR",
                        "DMR",
                        Strength.SYNC,
                        "repeated 48-bit DMR sync at TDMA burst spacing",
                        sourceTick(tick),
                    )
                },
                { tick, type ->
                    val check =
                        when (type) {
                            1,
                            2 -> "BPTC and valid RS(12,9) full link control"
                            3 -> "BPTC and valid CSBK CRC-16"
                            else -> "BPTC and valid data-header CRC-16"
                        }
                    note("DMR", "DMR", Strength.CONFIRMED, check, sourceTick(tick))
                },
            )
        else null
    private val rds =
        if (plan.rds)
            RdsMpxPipeline {}
                .apply {
                    observeGroups { index ->
                        note(
                            "RDS",
                            "FM broadcast RDS",
                            Strength.CONFIRMED,
                            "ordered A/B/C or C′/D checkwords",
                            origin + index * plan.rate / 256000,
                        )
                    }
                    start("identify", origin.toString(), 0)
                }
        else null
    internal val weatherBatch = if (plan.weather) IsmFskBatch() else null
    private val weatherDecoder =
        if (plan.weather) IsmFskDecoder(clock.copy(hardwareCenterHz = plan.target)) else null

    private fun weatherFound(r: IsmReading, sample: Long, corrected: Long) {
        val check =
            when (r.model) {
                "Fineoffset-WH51" -> "CRC-8, byte sum and sensor structure"
                "Bresser-6in1" -> "16-bit LFSR digest and byte sum"
                else -> "bitwise complement, population checksum and sensor structure"
            }
        note("ISM", r.model, Strength.CONFIRMED, check, sample)
    }

    fun weatherSamples(values: ShortArray, meta: IntArray, first: Long) {
        val batch = weatherBatch ?: return
        meta.copyInto(batch.meta)
        values.copyInto(batch.values, endIndex = meta[1])
        batch.centers[0] = plan.target
        weatherDecoder?.process(batch, first, ::weatherFound)
    }

    fun extended(id: Int, count: Int, first: Long, last: Long) {
        if (id == 7) {
            note(
                "YSF",
                "Yaesu System Fusion",
                Strength.CONFIRMED,
                "Valid FICH and data-channel CRC-16",
                sourceTick(last),
            )
        } else if (id == 8) {
            note(
                "DSTAR",
                "D-STAR DV",
                Strength.CONFIRMED,
                "Valid radio header PFCS-16",
                sourceTick(last),
            )
        } else if (id in 0..6) {
            val codes = arrayOf("P25", "NXDN", "NXDN", "DPMR", "DSTAR", "YSF", "FLEX")
            val names =
                arrayOf(
                    "P25 Phase 1",
                    "NXDN 6.25 kHz",
                    "NXDN 12.5 kHz",
                    "dPMR",
                    "D-STAR DV",
                    "Yaesu System Fusion",
                    "FLEX 1600/2",
                )
            val checks =
                arrayOf(
                    "LDU cadence and BCH-valid NID",
                    "FSW cadence and parity-checked LICH",
                    "FSW cadence and parity-checked LICH",
                    "FS2 cadence, Hamming CCH and CRC-7",
                    "21-frame slow-data cadence and descrambled type",
                    "frame cadence and convolutional/Golay FICH CRC-16",
                    "batch cadence and BCH/checksummed FIW",
                )
            if (count > 1) note(codes[id], names[id], Strength.SYNC, checks[id], sourceTick(first))
            note(codes[id], names[id], Strength.SYNC, checks[id], sourceTick(last))
        } else {
            val names = arrayOf("Wenet Classic", "Wenet v2", "Horus Binary v1", "Horus Binary v2")
            val image = id >= 20
            val kind = (id - 16) % 4
            note(
                "BALLOON",
                names[kind] + if (image) " · SSDV" else "",
                Strength.CONFIRMED,
                (if (kind < 2) "validated Wenet LDPC transport and CRC-16"
                else "complete Horus Golay transport and CRC-16") +
                    if (image) " and valid SSDV packet" else "",
                last,
            )
        }
    }

    private var lastInput = origin
    private var rdsTick = 0L
    private var prevI = 0.0
    private var prevQ = 0.0
    private var dc = 0.0
    private val fm = FloatArray(1025)
    private val am = FloatArray(1025)
    val features =
        SignalFeatureMeter(
            delaySamples * 1000 / plan.rate,
            min(23000.0, plan.selectedWidth / 2.0),
            retainComplex = !plan.wideFeatures,
            noiseModel = noiseModel,
        )

    private fun sourceTick(index: Long) =
        (origin + (index * plan.rate / 64000.0 - delaySamples).roundToLong()).coerceAtLeast(origin)

    private fun note(
        id: String,
        name: String,
        level: Strength,
        check: String,
        sample: Long,
        rf: Long = plan.target,
    ) {
        val key =
            if (id == "ISM" || id == "BALLOON" || id == "NXDN")
                id + "/" + name.removeSuffix(" · SSDV")
            else id
        val old = proofs[key]
        val coincidence = if (id == "ADSB") 1L else plan.rate / 1000L
        if (
            old != null &&
                (old.strength > level ||
                    old.strength == level && sample - old.lastSample <= coincidence)
        )
            return
        if (
            old != null &&
                old.strength == level &&
                (name == "AX.25" && old.name == "APRS" ||
                    name == "Mode S DF17" && old.name == "ADS-B" ||
                    id == "BALLOON" && old.name == name + " · SSDV")
        )
            return
        val previous = old?.takeIf { it.strength == level && it.name == name }
        proofs[key] =
            SignalProof(
                id,
                name,
                level,
                check,
                (previous?.count ?: 0) + 1,
                previous?.firstSample ?: sample,
                sample,
                rf,
            )
    }

    fun results() =
        proofs.values.sortedWith(
            compareByDescending<SignalProof> { it.strength }.thenByDescending { it.count }
        )

    private fun acceptAdsb(events: List<AdsbEvent>) {
        for (e in events) if (
            e is AdsbEvent.Frame && e.decoded.frame.df == 17 && e.decoded.frame.syndrome == 0
        )
            note(
                "ADSB",
                if (e.decoded.report is AdsbReport.Unsupported) "Mode S DF17" else "ADS-B",
                Strength.CONFIRMED,
                "DF17 with zero CRC-24 syndrome",
                (e.preambleSample - plan.adsbFilterDelay).coerceAtLeast(origin),
                AdsbIqEngine.CENTER_HZ,
            )
    }

    private fun acceptAis(events: List<AisEvent>) {
        for (e in events) if (e is AisEvent.Message && e.channel == plan.aisLane)
            note(
                "AIS",
                "AIS " + e.channel.nmea,
                Strength.CONFIRMED,
                "valid AIS payload and HDLC FCS",
                e.observedSample,
                e.channel.frequencyHz,
            )
    }

    fun accept(
        n: Int,
        t: LongArray,
        iq: FloatArray,
        magnitudes: DoubleArray,
        mpx: FloatArray,
        wire: ByteArray,
        aisCount: Int,
    ) {
        val first = t[3]
        val through = t[4]
        lastInput = through - 1
        val audioFirst = t[6]
        if (!plan.wideFeatures) features.push(iq, n)
        if (plan.spectrumOnly) return
        for (i in 0 until n) {
            val re = iq[4 * i].toDouble()
            val im = iq[4 * i + 1].toDouble()
            val angle = atan2(im * prevI - re * prevQ, re * prevI + im * prevQ)
            prevI = re
            prevQ = im
            fm[i] = (angle / PI).toFloat()
            sstv?.push(fm[i])
            ism?.push(re, im, audioFirst + i)
            rs41?.push(angle, audioFirst + i)
            val hz = angle * 64000 / (2 * PI)
            dmr?.push(hz, audioFirst + i)
            pager?.push(hz, audioFirst + i)
            if (acars != null) {
                val env = hypot(re, im)
                dc += .001 * (env - dc)
                am[i] = (env - dc).toFloat()
            }
        }
        if (n > 0) {
            aprs?.process(fm, n, audioFirst, pcmClock)?.forEach { e ->
                if (e is AprsEvent.Packet) {
                    val named = e.report != null && e.report !is AprsReport.Unsupported
                    note(
                        "APRS",
                        if (named) "APRS" else "AX.25",
                        Strength.CONFIRMED,
                        if (named) "AX.25 FCS and parsed APRS report"
                        else "valid AX.25 frame and FCS",
                        sourceTick(e.observedFlagEndSample),
                    )
                }
            }
            acars?.process(am, n, audioFirst, pcmClock)?.forEach { b ->
                note(
                    "ACARS",
                    "ACARS",
                    Strength.CONFIRMED,
                    "odd parity and valid block BCS",
                    sourceTick(b.observedSample),
                )
            }
        }
        if (adsb != null)
            acceptAdsb(
                adsb.processPoolMagnitudes(
                    magnitudes,
                    t[8].toInt(),
                    first,
                    through,
                    t[7],
                    origin,
                    clock,
                )
            )
        if (ais != null && aisClock != null) {
            batch.counts.fill(aisCount)
            acceptAis(ais.processDemodulated(batch, (through - first).toInt(), first, aisClock))
        }
        if (t[10] != 0L)
            m17?.accept(t[10].toInt(), t[11] != 0L, wire, t[12]) { e ->
                if (e is M17Event.Link)
                    note(
                        "M17",
                        "M17",
                        Strength.CONFIRMED,
                        "CRC-valid link setup frame",
                        sourceTick(t[12]),
                    )
            }
        if (rds != null && t[9] > 0) {
            rds.accept(mpx, rdsTick, t[9].toInt())
            rdsTick += t[9]
        }
    }

    fun finish() {
        weatherDecoder?.finish(lastInput, ::weatherFound)

        adsb?.let { acceptAdsb(it.finish()) }
        ais?.let { acceptAis(it.recoveryTail(recovered)) }
        acars?.finish()?.forEach {
            note(
                "ACARS",
                "ACARS",
                Strength.CONFIRMED,
                "odd parity and valid block BCS",
                sourceTick(it.observedSample),
            )
        }
        rds?.endOfInput()
    }

    override fun close() {
        adsb?.close()
        ais?.close()
        aprs?.close()
        rds?.close()
    }
}
