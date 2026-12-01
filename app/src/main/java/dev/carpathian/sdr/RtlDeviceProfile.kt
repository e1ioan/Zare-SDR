package dev.carpathian.sdr

import dev.carpathian.sdr.core.*

/** Driver-reported identity, not a claim of board authenticity. R860 uses the R820T enum. */
internal data class RtlDeviceIdentity(
    val manufacturer: String,
    val product: String,
    val serial: String,
    val tuner: Int,
    val usbStringsStatus: Int = 0,
) {
    val blogV4: Boolean
        get() =
            tuner == 6 &&
                usbStringsStatus == 0 &&
                manufacturer == "RTLSDRBlog" &&
                product == "Blog V4"

    val tunerName: String
        get() =
            when (tuner) {
                1 -> "E4000"
                2 -> "FC0012"
                3 -> "FC0013"
                4 -> "FC2580"
                5 -> "R820T/R860"
                6 -> "R828D"
                else -> "Unknown ($tuner)"
            }

    fun text(): String =
        listOf(
                "Manufacturer: ${label(manufacturer)}",
                "Product: ${label(product)}",
                "Serial: ${label(serial)}",
                "Tuner: $tunerName${if(blogV4) " · Blog V4" else ""}",
                if (usbStringsStatus < 0) "USB strings unavailable ($usbStringsStatus)" else "",
            )
            .filter(String::isNotEmpty)
            .joinToString("\n")

    companion object {
        private fun label(s: String) =
            s.take(255)
                .map { if (it.isISOControl()) ' ' else it }
                .joinToString("")
                .ifBlank { "Unknown" }

        fun fromNative(fields: Array<String>): RtlDeviceIdentity {
            require(fields.size == 5) { "RTL identity ABI mismatch" }
            val status = fields[4].toInt()
            return RtlDeviceIdentity(
                if (status >= 0) fields[0] else "",
                if (status >= 0) fields[1] else "",
                if (status >= 0) fields[2] else "",
                fields[3].toInt(),
                status,
            )
        }
    }
}

internal object RtlDeviceProfiles {
    val undiscovered = RtlCapabilities.discovery("Built-in RTL-SDR USB")

    fun capabilities(identity: RtlDeviceIdentity, gainCount: Int) =
        RtlCapabilities.opened(undiscovered, identity.tuner, identity.blogV4, gainCount)
}
