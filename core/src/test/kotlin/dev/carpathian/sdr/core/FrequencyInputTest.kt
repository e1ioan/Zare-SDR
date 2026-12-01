package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class FrequencyInputTest {
    @Test
    fun acceptsLocaleDecimalSeparatorsAndPreservesHertz() {
        assertEquals(100_700_000L, FrequencyInput.parseMhz(" 100,7 "))
        assertEquals(145_800_123L, FrequencyInput.parseMhz("145.800123"))
        assertEquals(145_800_124L, FrequencyInput.parseMhz("145.8001235"))
        assertEquals(7_000_000L, FrequencyInput.parseMhz("7"))
        assertEquals(1_000_000L, FrequencyInput.parseMhz("1"))
        assertEquals(2_200_000_000L, FrequencyInput.parseMhz("2200"))
        assertEquals(1_766_000_000L, FrequencyInput.parseMhz("1766"))
    }

    @Test
    fun rejectsMissingAmbiguousAndOutOfRangeInput() {
        listOf(
                "",
                "NaN",
                "Infinity",
                "1e999999999",
                "100,7.2",
                "0.0009",
                "2200.1",
                "-1",
                "999999999999999999999",
            )
            .forEach { value ->
                assertFailsWith<IllegalArgumentException>(value) { FrequencyInput.parseMhz(value) }
            }
    }
}
