package dev.carpathian.sdr.core.decoders.acars

import dev.carpathian.sdr.core.decoders.PacketClock
import kotlin.math.*

/**
 * Streaming noncoherent MSK matched filters, NRZI, bit sync and strict ACARS framing. Sixteen
 * acquisition phases share a fixed sample ring. Symbol-boundary zero tracking follows small clock
 * errors. No silence padding, network, Android or speaker clock.
 */
class AcarsEngine {
    companion object {
        const val MAX_BLOCK_SAMPLES = 8192
        val RATES = setOf(12000, 24000, 44100, 48000, 64000, 96000)

        fun validate(pcm: FloatArray, count: Int, first: Long, clock: PacketClock) {
            require(clock.sampleRate in RATES)
            require(count in 1..min(pcm.size, MAX_BLOCK_SAMPLES) && first >= 0)
            val end = Math.addExact(first, count.toLong())
            clock.utcMillis(first)
            clock.utcMillis(end)
            for (i in 0 until count) require(pcm[i].isFinite())
        }

        private val low = DoubleArray(24) { sin(PI * (it + 0.5) / 24) }
        private val high = DoubleArray(24) { sin(2 * PI * (it + 0.5) / 24) }
    }

    private val ring = DoubleArray(512)
    private var local = 0L
    private var origin = 0L
    private var clock: PacketClock? = null
    private var next: Long? = null
    private var dc = 0.0
    private var lanes = emptyArray<Lane>()
    private var lastPublishedEnd = Long.MIN_VALUE
    var rejectedCandidates = 0L
        private set

    var acceptedBlocks = 0L
        private set

    fun reset() {
        clock = null
        next = null
        local = 0
        dc = 0.0
        ring.fill(0.0)
        lanes = emptyArray()
        lastPublishedEnd = Long.MIN_VALUE
    }

    /** Finalize only symbol windows entirely supported by actual input; no padded tail. */
    fun finish(): List<AcarsBlock> {
        val out = ArrayList<AcarsBlock>()
        for (lane in lanes) {
            if (lane.end <= local - 1 && ceil(lane.end - lane.period / 48) <= local - 1)
                lane.symbol(out, false)
        }
        reset()
        return out
    }

    fun process(pcm: FloatArray, count: Int, first: Long, source: PacketClock): List<AcarsBlock> {
        validate(pcm, count, first, source)
        if (clock != source || next != first) {
            reset()
            clock = source
            origin = first
            val t = source.sampleRate / 2400.0
            lanes = Array(16) { Lane(t, 2 * t + it * t / 16) }
        }
        val out = ArrayList<AcarsBlock>()
        val alpha = 1 - exp(-2 * PI * 15 / source.sampleRate)
        for (i in 0 until count) {
            val x = pcm[i].toDouble()
            dc += alpha * (x - dc)
            ring[(local and 511).toInt()] = x - dc
            for (lane in lanes) {
                if (local >= lane.readyAt) {
                    lane.symbol(out)
                }
            }
            local++
        }
        next = first + count
        return out
    }

    private fun sample(at: Double): Double {
        // Every caller samples a nonnegative segment-relative position.
        val f = at.toLong()
        val a = ring[(f and 511).toInt()]
        return a + (ring[((f + 1) and 511).toInt()] - a) * (at - f)
    }

    private inner class Lane(val period: Double, var end: Double) {
        var readyAt = ceil(end + period * 0.15 + 1).toLong()
        private val offsets = DoubleArray(24) { (it + 0.5) * period / 24 }
        var previous = 0
        var shift = 0
        var collecting = false
        var inverted = false
        var bits = 0
        var byte = 0
        val wire = ByteArray(AcarsBlock.MAX_WIRE_BYTES)
        var size = 0
        var suffix = -1

        fun symbol(out: MutableList<AcarsBlock>, track: Boolean = true) {
            var a = 0.0
            var b = 0.0
            val start = end - period
            val lowFilter = low
            val highFilter = high
            for (j in 0 until 24) {
                val v = sample(start + offsets[j])
                a += v * lowFilter[j]
                b += v * highFilter[j]
            }
            if (abs(a) > abs(b)) previous = previous xor 1 // 1200Hz changes NRZI state
            val bit = previous
            shift = (shift ushr 1) or (bit shl 31)
            if (!collecting) {
                // Last four bytes, sent LSB first: '*' SYN SYN SOH. Allow global data polarity.
                if (shift == 0x0116162a || shift.inv() == 0x0116162a) {
                    inverted = shift != 0x0116162a
                    collecting = true
                    bits = 0
                    byte = 0
                    size = 1
                    suffix = -1
                    wire[0] = 1
                }
            } else {
                byte = byte or ((bit xor if (inverted) 1 else 0) shl bits)
                if (++bits == 8) {
                    bits = 0
                    if (size == wire.size) {
                        collecting = false
                        rejectedCandidates++
                    } else {
                        wire[size++] = byte.toByte()
                        // Fixed header STX/ETX position; label may itself contain DEL.
                        if (suffix < 0 && size >= 14 && (byte == 0x83 || byte == 0x97))
                            suffix = size - 1
                        if (suffix >= 0 && size == suffix + 4) {
                            val observed = origin + floor(end).toLong()
                            val block = AcarsBlock.parse(wire.copyOf(size), clock!!, observed)
                            if (block == null) rejectedCandidates++
                            else if (
                                lastPublishedEnd == Long.MIN_VALUE ||
                                    observed - lastPublishedEnd > period * 3
                            ) {
                                lastPublishedEnd = observed
                                acceptedBlocks++
                                out.add(block)
                            }
                            collecting = false
                        }
                    }
                    byte = 0
                }
            }
            // Track the nearby sign crossing, avoiding the half-symbol crossing of 2400Hz.
            var correction = 0.0
            // The old implementation discarded this search result while acquiring.
            if (track && collecting) {
                var best = period * 0.16
                val from = floor(end - period * 0.14).toLong()
                val until = ceil(end + period * 0.14).toLong()
                for (k in from until until) {
                    val x = sample(k.toDouble())
                    val y = sample(k + 1.0)
                    if (x * y < 0 && abs(y - x) > 1e-10) {
                        val error = k - x / (y - x) - end
                        if (abs(error) < best) {
                            best = abs(error)
                            correction = error
                        }
                    }
                }
            }
            end += period + (if (collecting) correction * 0.3 else 0.0)
            readyAt = ceil(end + period * 0.15 + 1).toLong()
        }
    }
}
