package dev.carpathian.sdr.core.signalid

import dev.carpathian.sdr.core.decoders.ism.*
import kotlin.math.*

/**
 * Pulse edges at the private channel's 64 kS/s clock. An adjacent sensor can never contribute
 * through the production receiver's much wider ISM envelope.
 */
internal class IsmProbe(private val proof: (String, Strength, String, Long) -> Unit) {
    private var dcI = 0.0
    private var dcQ = 0.0
    private var noise = 0.0
    private var smooth = 0.0
    private var peak = .004
    private var level = false
    private var edge = 0L
    private var highWidth = 0.0
    private var next = 0
    private val gaps =
        doubleArrayOf(
            650.0,
            1250.0,
            1300.0,
            1700.0,
            2400.0,
            2800.0,
            3100.0,
            4000.0,
            5000.0,
            5500.0,
            7500.0,
            9500.0,
            12000.0,
            15000.0,
        )
    private val repeats = LinkedHashMap<String, Long>()
    private val parser = IsmPulseDecoder { r, tick ->
        val key = r.model + "/" + r.bits.hex
        val prior = repeats.put(key, tick)
        if (repeats.size > 32) repeats.remove(repeats.keys.first())
        val corroborated = r.repetitions >= 2 || prior != null && tick - prior in 640L..128000L
        if (corroborated) {
            val checked = r.integrity != IsmIntegrity.REPEATED_NO_CHECKSUM
            val check =
                when (r.integrity) {
                    IsmIntegrity.CRC8 -> "profile CRC-8 and repeated structured frame"
                    IsmIntegrity.CHECKSUM -> "profile checksum and repeated structured frame"
                    IsmIntegrity.REPEATED_NO_CHECKSUM ->
                        "matching structured sensor repeats without a checksum"
                }
            proof(r.model, if (checked) Strength.CONFIRMED else Strength.SYNC, check, tick)
        }
    }

    fun push(i: Double, q: Double, t: Long) {
        if (!level) {
            dcI += (i - dcI) / 2048
            dcQ += (q - dcQ) / 2048
        }
        val amplitude = hypot(i - dcI, q - dcQ)
        smooth += (amplitude - smooth) * .9
        peak =
            max(smooth, noise + (peak - noise) * (if (!level && t - edge > 640) .9992 else .99996))
        val threshold =
            max(
                noise * (if (level) 1.5 else 2.0),
                noise + max(.00012, peak - noise) * (if (level) .25 else .45),
            )
        val on = smooth > threshold
        noise += (smooth - noise) * (if (smooth < noise) .08 else .004)
        if (on != level && t - edge >= 2) {
            val us = (t - edge) * 15.625
            if (level) {
                highWidth = us
                parser.lowStarted()
                next = 0
            } else if (highWidth > 0) parser.low(highWidth, us, t, true)
            level = on
            edge = t
        }
        if (!level && highWidth > 0 && next < gaps.size && (t - edge) * 15.625 >= gaps[next]) {
            parser.low(highWidth, (t - edge) * 15.625, t, false)
            next++
        }
    }
}
