package dev.carpathian.sdr.core.decoders.rds

/**
 * Immutable, conservative station snapshot. null means unobserved; complete flags reflect coverage.
 */
data class RdsStation(
    val pi: Int?,
    val ps: String?,
    val psComplete: Boolean,
    val radioText: String?,
    val radioTextComplete: Boolean,
    val pty: Int?,
    val tp: Boolean?,
    val ta: Boolean?,
    val textAb: Int?,
    val groupType: Int?,
    val groupVersion: Char?,
    val stale: Boolean = false,
)

data class RdsProvenance(
    val sourceId: String,
    val segmentId: String,
    val originalFirstSample: Long,
    val originalRate: Int,
    val bitIndex: Long,
    /** Last recovered bit's actual MPX sample index, or null for untimed bit fixtures. */
    val recoveredMpxSample: Long? = null,
    /** Original upstream 256 kHz MPX sample, if a clock-mapped converter was used. */
    val sourceSampleIndex: Long? = null,
    val sourceSampleRate: Int? = null,
)

sealed interface RdsEvent {
    data class Station(val value: RdsStation, val provenance: RdsProvenance) : RdsEvent

    data class Status(
        val locked: Boolean,
        val reason: String,
        val validGroups: Long,
        val invalidBlocks: Long,
        val syncLosses: Long,
        val provenance: RdsProvenance,
    ) : RdsEvent
}

/** Group parser applies no error correction: only exact CRC + matching offset checks are valid. */
internal class RdsStationAssembler(private val publish: (RdsStation) -> Unit) {
    private var pi: Int? = null
    private var ps = CharArray(8) { ' ' }
    private var psMask = 0
    private var rt = CharArray(64) { ' ' }
    private var rtMask = 0
    private var rtSize = 64
    private var ab: Int? = null
    private var pty: Int? = null
    private var tp: Boolean? = null
    private var ta: Boolean? = null
    private var type: Int? = null
    private var version: Char? = null
    private var last: RdsStation? = null

    fun reset() {
        pi = null
        ps.fill(' ')
        psMask = 0
        rt.fill(' ')
        rtMask = 0
        rtSize = 64
        ab = null
        pty = null
        tp = null
        ta = null
        type = null
        version = null
        last = null
    }

    fun snapshot(stale: Boolean = false) =
        RdsStation(
            pi,
            if (psMask == 0) null else String(ps).trimEnd(),
            psMask == 15,
            if (rtMask == 0) null else radioText(),
            radioTextComplete(),
            pty,
            tp,
            ta,
            ab,
            type,
            version,
            stale,
        )

    private fun radioText(): String {
        val limit = (0 until rtSize).firstOrNull { rt[it] == '\r' } ?: rtSize
        return String(rt, 0, limit).trimEnd()
    }

    private fun radioTextComplete(): Boolean {
        if (rtMask == 0) return false
        val end = (0 until rtSize).firstOrNull { rt[it] == '\r' }
        val count = if (end != null) end / (if (rtSize == 64) 4 else 2) + 1 else 16
        return (rtMask and ((1 shl count) - 1)) == ((1 shl count) - 1)
    }

    fun accept(w: IntArray) {
        val newPi = w[0]
        if (pi != newPi) {
            reset()
            pi = newPi
        }
        val b = w[1]
        type = (b ushr 12) and 15
        version = if ((b and 0x0800) == 0) 'A' else 'B'
        tp = (b and 0x0400) != 0
        pty = (b ushr 5) and 31
        if (type == 0) {
            ta = (b and 0x10) != 0
            val seg = b and 3
            val c0 = RdsCharset.decode((w[3] ushr 8) and 255)
            val c1 = RdsCharset.decode(w[3] and 255)
            // Repeated changes to a PS segment invalidate all other fragments.
            if (psMask and (1 shl seg) != 0 && (ps[seg * 2] != c0 || ps[seg * 2 + 1] != c1)) {
                psMask = 0
                ps.fill(' ')
            }
            ps[seg * 2] = c0
            ps[seg * 2 + 1] = c1
            psMask = psMask or (1 shl seg)
        }
        if (type == 2) {
            val newAb = (b ushr 4) and 1
            val newSize = if (version == 'A') 64 else 32
            if (ab != newAb || rtSize != newSize) {
                ab = newAb
                rtSize = newSize
                rt.fill(' ')
                rtMask = 0
            }
            val seg = b and 15
            val bytes =
                if (version == 'A') intArrayOf(w[2] ushr 8, w[2], w[3] ushr 8, w[3])
                else intArrayOf(w[3] ushr 8, w[3])
            val length = bytes.size
            if (
                rtMask and (1 shl seg) != 0 &&
                    bytes.indices.any {
                        rt[seg * length + it] != RdsCharset.decode(bytes[it] and 255)
                    }
            ) {
                rtMask = 0
                rt.fill(' ')
            }
            bytes.forEachIndexed { index, byte ->
                rt[seg * length + index] = RdsCharset.decode(byte and 255)
            }
            rtMask = rtMask or (1 shl seg)
        }
        val snap = snapshot()
        if (last != snap) {
            last = snap
            publish(snap)
        }
    }
}
