package dev.carpathian.sdr.core

/** Presentation palettes. The original mapping remains available for existing callers. */
enum class WaterfallPalette(val id: String, val label: String, private val anchors: IntArray) {
    ORIGINAL(
        "original",
        "Original",
        intArrayOf(
            0xff020406.toInt(),
            0xff06101a.toInt(),
            0xff00cfe5.toInt(),
            0xffffdf62.toInt(),
            0xfff44838.toInt(),
        ),
    ),
    COOL_BLUE(
        "cool-blue",
        "Cool Blue",
        intArrayOf(
            0xff000000.toInt(),
            0xff020a26.toInt(),
            0xff073fa8.toInt(),
            0xff159cf0.toInt(),
            0xffa5edff.toInt(),
            0xffffffff.toInt(),
        ),
    ),
    AMBER(
        "amber",
        "Amber",
        intArrayOf(
            0xff000000.toInt(),
            0xff281300.toInt(),
            0xff874300.toInt(),
            0xffe99618.toInt(),
            0xffffd88b.toInt(),
            0xffffffff.toInt(),
        ),
    ),
    CLASSIC(
        "classic-sdr",
        "Classic SDR",
        intArrayOf(
            0xff000000.toInt(),
            0xff000080.toInt(),
            0xff0068ff.toInt(),
            0xff00dfff.toInt(),
            0xff15d35c.toInt(),
            0xffffe839.toInt(),
            0xffff8c22.toInt(),
            0xffff2828.toInt(),
        ),
    ),
    // Sixteen samples from Matplotlib's Viridis and Inferno colormap reference, interpolated below.
    // https://matplotlib.org/stable/users/explain/colors/colormaps.html
    VIRIDIS(
        "viridis",
        "Viridis",
        intArrayOf(
            0xff440154.toInt(),
            0xff481a6c.toInt(),
            0xff472f7d.toInt(),
            0xff414487.toInt(),
            0xff39568c.toInt(),
            0xff31688e.toInt(),
            0xff2a788e.toInt(),
            0xff23888e.toInt(),
            0xff1f988b.toInt(),
            0xff22a884.toInt(),
            0xff35b779.toInt(),
            0xff54c568.toInt(),
            0xff7ad151.toInt(),
            0xffa5db36.toInt(),
            0xffd2e21b.toInt(),
            0xfffde725.toInt(),
        ),
    ),
    INFERNO(
        "inferno",
        "Inferno",
        intArrayOf(
            0xff000004.toInt(),
            0xff0c0826.toInt(),
            0xff240c4f.toInt(),
            0xff420a68.toInt(),
            0xff5d126e.toInt(),
            0xff781c6d.toInt(),
            0xff932667.toInt(),
            0xffae305c.toInt(),
            0xffc73e4c.toInt(),
            0xffdd513a.toInt(),
            0xffed6925.toInt(),
            0xfff8850f.toInt(),
            0xfffca50a.toInt(),
            0xfffac62d.toInt(),
            0xfff2e661.toInt(),
            0xfffcffa4.toInt(),
        ),
    ),
    GRAYSCALE("grayscale", "Grayscale", intArrayOf(0xff000000.toInt(), 0xffffffff.toInt()));

    val emptyColor: Int
        get() = if (this == ORIGINAL) 0xff20242b.toInt() else 0xff000000.toInt()

    private val table =
        IntArray(256) { index ->
            val position = index / 255f * anchors.lastIndex
            val low = position.toInt().coerceAtMost(anchors.lastIndex - 1)
            val fraction = position - low
            var color = 0xff000000.toInt()
            for (shift in 16 downTo 0 step 8) {
                val a = (anchors[low] ushr shift) and 255
                val b = (anchors[low + 1] ushr shift) and 255
                color = color or ((a + (b - a) * fraction).toInt() shl shift)
            }
            color
        }

    /** New palettes use precomputed lookups. Original delegates to the exact legacy gradient. */
    fun argb(fraction: Float): Int {
        val value = if (fraction.isNaN()) 0f else fraction.coerceIn(0f, 1f)
        return if (this == ORIGINAL) WaterfallHistory.color(-100f + value * 45f, -100f)
        else table[(value * 255).toInt()]
    }

    companion object {
        fun fromId(id: String?): WaterfallPalette? = entries.firstOrNull { it.id == id }
    }
}
