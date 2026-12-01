package dev.carpathian.sdr

/** Saveable UI routes only; never owns radio or decoder state. */
internal enum class SatellitePage(val tab: Int) {
    PASSES(0),
    LIVE(1),
    SATELLITES(2),
    DETAIL(2),
    SETTINGS(3);

    companion object {
        fun at(tab: Int, detail: Boolean = false) =
            when (tab) {
                0 -> PASSES
                1 -> LIVE
                2 -> if (detail) DETAIL else SATELLITES
                3 -> SETTINGS
                else -> error("Unknown satellite tab")
            }
    }
}

internal object SatelliteTabHistory {
    val initial = listOf(SatellitePage.PASSES.name)

    fun open(history: List<String>, page: SatellitePage): List<String> {
        if (history.last() == page.name) return history
        // The catalogue button/chip goes up from detail, rather than creating a Back loop.
        if (history.last() == SatellitePage.DETAIL.name && page == SatellitePage.SATELLITES) {
            val prior = history.dropLast(1)
            return if (prior.lastOrNull() == page.name) prior else prior + page.name
        }
        val next = history + page.name
        return if (next.size <= 32) next else listOf(next.first()) + next.takeLast(31)
    }

    fun back(history: List<String>, splitLayout: Boolean = false): List<String> {
        val prior = if (history.size > 1) history.dropLast(1) else initial
        // Both catalogue and detail are already visible in the split layout.
        return if (
            splitLayout &&
                history.last() == SatellitePage.DETAIL.name &&
                prior.last() == SatellitePage.SATELLITES.name &&
                prior.size > 1
        )
            prior.dropLast(1)
        else prior
    }
}
