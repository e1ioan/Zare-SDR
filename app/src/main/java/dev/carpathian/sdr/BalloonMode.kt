package dev.carpathian.sdr

/** Persisted values 0..2 retain their build-199 meaning; detection is never persisted. */
internal object BalloonMode {
    const val AUTO = 3
    val menu = listOf(AUTO, 0, 1, 2)

    fun label(profile: Int) =
        when (profile) {
            0 -> "Wenet Classic"
            1 -> "Wenet v2"
            2 -> "Horus"
            else -> "Auto"
        }

    fun restored(value: Int?) = value?.takeIf { it in 0..3 } ?: AUTO

    fun eligible(rate: Int, bandwidth: Int, offset: Long): Int =
        (0..2).fold(0) { mask, p ->
            if (balloonAccepts(rate, bandwidth, offset, p)) mask or (1 shl p) else mask
        }

    fun exclusions(mask: Int): String {
        val excluded = (0..2).filter { mask and (1 shl it) == 0 }
        return if (excluded.isEmpty()) ""
        else
            "Excluded by current input rate/bandwidth/offset: ${excluded.joinToString { label(it) }}"
    }

    fun status(selected: Int, locked: Boolean) =
        if (locked && selected in 0..2) "${label(selected)} · locked" else "Searching"
}
