package dev.carpathian.sdr.core.decoders

/** YSFGateway short GPS (22 62). Other application types are retained as received data. */
object YsfGps {
    fun parse(bytes: ByteArray): YsfFix? {
        fun u(i: Int) = bytes[i].toInt() and 255
        if (bytes.size < 16 || u(1) != 0x22 || u(2) != 0x62) return null
        val tail = (bytes.size - 2 downTo 14).firstOrNull { u(it) == 3 } ?: return null
        if ((0..tail).sumOf { u(it) } and 255 != u(tail + 1)) return null
        for (i in 5..10) if ((u(i) shr 4) !in listOf(3, 5) || (u(i) and 15) > 9) return null
        fun pair(i: Int) = (u(i) and 15) * 10 + (u(i + 1) and 15)
        val latD = pair(5)
        val latM = pair(7)
        if (latD > 89 || latM > 59) return null
        val lat = (latD + (latM + pair(9) / 100.0) / 60.0) * (if (u(8) shr 4 == 5) 1 else -1)
        val x = u(11)
        val lonD =
            if (u(9) shr 4 == 3) {
                if (x !in 0x26..0x7f) return null
                x - 0x26 + 10
            } else
                when (x) {
                    in 0x76..0x7f -> x - 0x76
                    in 0x6c..0x75 -> x - 0x6c + 100
                    in 0x26..0x6b -> x - 0x26 + 110
                    else -> return null
                }
        val m = u(12)
        val minutes =
            when (m) {
                in 0x58..0x61 -> m - 0x58
                in 0x26..0x57 -> m - 0x26 + 10
                else -> return null
            }
        if (u(13) !in 0x1c..0x7f) return null
        val lon =
            (lonD + (minutes + (u(13) - 0x1c) / 100.0) / 60.0) * (if (u(10) shr 4 == 3) 1 else -1)
        return YsfFix(lat, lon)
    }
}
