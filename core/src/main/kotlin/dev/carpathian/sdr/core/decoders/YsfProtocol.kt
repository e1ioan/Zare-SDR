package dev.carpathian.sdr.core.decoders

import java.io.ByteArrayOutputStream

data class YsfIdentity(
    val source: String? = null,
    val destination: String? = null,
    val sourceId: String? = null,
    val destinationId: String? = null,
    val uplink: String? = null,
    val downlink: String? = null,
)

data class YsfFix(val latitude: Double, val longitude: Double)

data class YsfPositionReport(
    override val source: IqClock,
    override val observedSample: Long,
    val fraction96000: Int,
    val callsign: String,
    val fix: YsfFix,
) : PacketReport {
    override val protocol = "ysf"
}

data class YsfFrame(
    val fi: Int,
    val cm: Int,
    val bn: Int,
    val bt: Int,
    val fn: Int,
    val ft: Int,
    val dt: Int,
    val dg: Int?,
    val first: ByteArray?,
    val second: ByteArray?,
) {
    val mode
        get() = listOf("DN · V/D1", "DW · Data FR", "DN · V/D2", "VW · Voice FR")[dt]

    val subheader
        get() = fi == 1 && dt == 3 && fn == 0 && ft == 1

    companion object {
        fun fromNative(w: ByteArray): YsfFrame {
            fun u(i: Int) = w[i].toInt() and 255
            fun block(i: Int): ByteArray? {
                val n = u(4 + i)
                require(n == 0 || n == 10 || n == 20)
                return if (n == 0) null else w.copyOfRange(6 + 20 * i, 6 + 20 * i + n)
            }
            return YsfFrame(
                u(0) shr 6,
                (u(0) shr 2) and 3,
                u(0) and 3,
                u(1) shr 6,
                (u(1) shr 3) and 7,
                u(1) and 7,
                u(2) and 3,
                u(3).takeIf { it in 0..99 },
                block(0),
                block(1),
            )
        }
    }
}

sealed interface YsfEvent {
    data class Frame(val fields: YsfFrame, val identity: YsfIdentity) : YsfEvent

    data class Data(val bytes: ByteArray, val identity: YsfIdentity, val fix: YsfFix?) : YsfEvent

    data class End(val discardAudio: Boolean) : YsfEvent
}

private fun ByteArray.field(
    at: Int,
    n: Int,
    opaque: Boolean = false,
    address: Boolean = false,
): String? {
    val bytes = copyOfRange(at, at + n)
    if (bytes.all { it == 32.toByte() } || bytes.all { it == 0.toByte() }) return null
    if (bytes.any { (it.toInt() and 255) !in 32..126 })
        return if (opaque) bytes.joinToString("") { "%02X".format(it) } else null
    val raw = bytes.toString(Charsets.US_ASCII)
    return if (opaque) raw else raw.trim().takeIf { address || it.any(Char::isLetterOrDigit) }
}

private fun YsfIdentity.destination(bytes: ByteArray, cm: Int) =
    if (cm == 1)
        copy(
            destination = null,
            destinationId = bytes.field(0, 5, true),
            sourceId = bytes.field(5, 5, true),
        )
    else copy(destination = bytes.field(0, 10, address = true), destinationId = null)

private fun metadata(f: YsfFrame, old: YsfIdentity): YsfIdentity {
    val a = f.first
    val b = f.second
    fun csd1(base: YsfIdentity) =
        a?.let { base.destination(it, f.cm).copy(source = it.field(10, 10)) } ?: YsfIdentity()
    fun csd2(base: YsfIdentity, bytes: ByteArray?) =
        bytes?.let { base.copy(downlink = it.field(0, 10), uplink = it.field(10, 10)) } ?: base
    fun rem4(base: YsfIdentity, bytes: ByteArray?, at: Int) =
        bytes?.field(at, 5, true)?.let { base.copy(sourceId = it) } ?: base
    if (f.fi != 1 || (f.dt == 1 && f.fn == 0)) return csd2(csd1(old), b)
    return when (f.dt) {
        0 ->
            when (f.fn) {
                0 -> csd1(old)
                1 -> csd2(old, a)
                2 -> rem4(old, a, 15)
                else -> old
            }
        1 -> if (f.fn == 1) rem4(old, a, 15) else old
        2 ->
            when (f.fn) {
                0 -> a?.let { old.destination(it, f.cm) } ?: YsfIdentity()
                1 -> old.copy(source = a?.field(0, 10))
                2 -> old.copy(downlink = a?.field(0, 10))
                3 -> old.copy(uplink = a?.field(0, 10))
                5 -> rem4(old, a, 5)
                else -> old
            }
        else -> if (f.subheader) rem4(old, a, 15) else old
    }
}

// One instance per continuous source epoch. The input clock is the original complex-sample grid.
class YsfProtocol(private val rate: Int) {
    private var id = YsfIdentity()
    private var last: YsfFrame? = null
    private var latest = -1L
    private var context = false
    private val data = YsfAssembly()

    fun end(discardAudio: Boolean, emit: (YsfEvent) -> Unit) {
        if (context) emit(YsfEvent.End(discardAudio))
        context = false
        last = null
        latest = -1
        id = YsfIdentity()
        data.reset()
    }

    fun reject(emit: (YsfEvent) -> Unit) = end(true, emit)

    fun accept(f: YsfFrame, sample: Long, emit: (YsfEvent) -> Unit) {
        if (f.fi !in 0..2 || f.cm == 2 || f.fn > f.ft || f.bn > f.bt) {
            reject(emit)
            return
        }
        val previous = last
        val adjacent = latest < 0 || (sample - latest) in (rate * 9L / 100)..(rate * 11L / 100)
        if (
            !adjacent ||
                f.fi == 0 ||
                (previous != null &&
                    (previous.cm != f.cm ||
                        previous.dg != f.dg ||
                        ((previous.dt == 1) != (f.dt == 1)) ||
                        (previous.fi == 1 &&
                            f.fi == 1 &&
                            f.dt != 3 &&
                            (f.fn != (previous.fn + 1) % (previous.ft + 1) ||
                                (f.fn != 0 && (f.dt != previous.dt || f.ft != previous.ft))))))
        )
            end(true, emit)
        if (f.fi == 2 && !context) return
        var next = metadata(f, id)
        if (
            context &&
                ((id.source != null && next.source != null && id.source != next.source) ||
                    (id.sourceId != null &&
                        next.sourceId != null &&
                        id.sourceId != next.sourceId) ||
                    (id.destination != null &&
                        next.destination != null &&
                        id.destination != next.destination) ||
                    (id.destinationId != null &&
                        next.destinationId != null &&
                        id.destinationId != next.destinationId))
        ) {
            end(true, emit)
            if (f.fi == 2) return
            next = metadata(f, id)
        }
        if (f.fi == 0 && f.first == null && f.second == null) return
        context = true
        id = next
        latest = sample
        last = f
        emit(YsfEvent.Frame(f, id))
        if (f.fi == 2) {
            end(false, emit)
            return
        }
        if (f.fi != 1) return
        data.feed(f, id)?.let { bytes ->
            val fix = if (f.dt in listOf(0, 2) && id.source != null) YsfGps.parse(bytes) else null
            emit(YsfEvent.Data(bytes, id, fix))
        }
    }
}

// Table 4-3/4-4 voice data rolls within one block. Data FR table 4-5 repeats
// CSD1/CSD2/CSD3 per block; at most four 260-byte application segments.
private class YsfAssembly {
    private val bytes = ByteArrayOutputStream(1040)
    private var owner: YsfIdentity? = null
    private var nextFrame = 0
    private var nextBlock = 0
    private var dt = -1
    private var bt = -1
    private var ft = -1
    private var dg: Int? = null

    fun reset() {
        bytes.reset()
        owner = null
        dt = -1
    }

    fun feed(f: YsfFrame, id: YsfIdentity): ByteArray? {
        val start =
            when (f.dt) {
                0 -> 3
                1 -> 1
                2 -> 6
                else -> {
                    reset()
                    return null
                }
            }
        // Require a verified per-block source for multi-block DW.
        if (f.dt == 1 && f.fn == 0 && (f.first == null || f.second == null)) {
            reset()
            return null
        }
        if (f.fn < start) {
            if (
                f.dt != 1 ||
                    f.bn == 0 ||
                    f.bn != nextBlock ||
                    f.bt != bt ||
                    f.dg != dg ||
                    owner?.source != id.source ||
                    f.fn != 0
            )
                reset()
            return null
        }
        if (f.fn == start && (f.dt != 1 || f.bn == 0)) {
            reset()
            owner = id
            nextFrame = start
            nextBlock = f.bn
            dt = f.dt
            bt = f.bt
            ft = f.ft
            dg = f.dg
        }
        if (
            dt != f.dt ||
                bt != f.bt ||
                dg != f.dg ||
                (f.fn != start && ft != f.ft) ||
                nextBlock != f.bn ||
                nextFrame != f.fn ||
                owner?.source != id.source ||
                owner?.destination != id.destination ||
                owner?.sourceId != id.sourceId ||
                owner?.destinationId != id.destinationId ||
                f.first == null ||
                (f.dt == 1 && f.second == null)
        ) {
            reset()
            return null
        }
        ft = f.ft
        if (f.dt != 1 || f.fn != 1) bytes.write(f.first)
        if (f.dt == 1) bytes.write(requireNotNull(f.second))
        if (f.fn != f.ft) {
            nextFrame++
            return null
        }
        if (f.dt == 1 && f.bn < f.bt) {
            nextBlock++
            nextFrame = start
            return null
        }
        return bytes.toByteArray().also { reset() }
    }
}
