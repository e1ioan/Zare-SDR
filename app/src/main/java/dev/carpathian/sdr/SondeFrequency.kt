package dev.carpathian.sdr

import android.content.SharedPreferences
import androidx.core.content.edit
import dev.carpathian.sdr.core.FrequencyInput

/** Remember an operator's frequency, never claim the band midpoint is a station. */
internal object SondeFrequency {
    fun valid(hz: Long) = hz in 400150000L..406000000L

    fun last(prefs: SharedPreferences) = prefs.getLong("lastSondeHzV1", 0).takeIf(::valid)

    fun initial(prefs: SharedPreferences, current: Long) =
        last(prefs) ?: current.takeIf(::valid) ?: 403000000L

    fun parse(text: String) =
        FrequencyInput.parseMhz(text).also { require(valid(it)) { "Enter 400.150–406.000 MHz" } }

    fun remember(prefs: SharedPreferences, hz: Long) {
        require(valid(hz))
        prefs.edit { putLong("lastSondeHzV1", hz) }
    }
}
