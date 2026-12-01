package dev.carpathian.sdr.core

import java.math.BigDecimal
import java.math.RoundingMode

/** MHz entry accepts either decimal separator without depending on the phone locale. */
object FrequencyInput {
    val RADIO_RANGE_HZ = 1_000L..2_200_000_000L

    fun parseMhz(text: String, rangeHz: LongRange = RADIO_RANGE_HZ): Long {
        fun rangeMessage() =
            "Enter a frequency from ${mhz(rangeHz.first)} to ${mhz(rangeHz.last)} MHz"
        val value = text.trim().replace(',', '.')
        require(value.length <= 32 && value.matches(Regex("""[0-9]+(\.[0-9]+)?"""))) {
            "Enter a frequency in MHz, for example 100.7"
        }
        val hz =
            try {
                BigDecimal(value)
                    .multiply(BigDecimal(1_000_000))
                    .setScale(0, RoundingMode.HALF_UP)
                    .longValueExact()
            } catch (e: ArithmeticException) {
                throw IllegalArgumentException(rangeMessage(), e)
            } catch (e: NumberFormatException) {
                throw IllegalArgumentException("Enter a frequency in MHz, for example 100.7", e)
            }
        require(hz in rangeHz) { rangeMessage() }
        return hz
    }

    private fun mhz(hz: Long) = BigDecimal.valueOf(hz, 6).stripTrailingZeros().toPlainString()
}
