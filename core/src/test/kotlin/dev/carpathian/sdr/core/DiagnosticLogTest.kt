package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class DiagnosticLogTest {
    @Test
    fun longRunsStaySmallAndFinalErrorsAndTotalsAreRetained() {
        val log = DiagnosticLog(1000, 5)
        repeat(1800) { log.add("MIN $it " + "x".repeat(80)) }
        log.add("ERROR unplugged")
        log.add("RF END total=1000")
        log.add("AUDIO END starve=2")
        val text = log.text()
        assertTrue(text.length < 1050)
        assertTrue(text.contains("older log lines omitted"))
        assertTrue(text.contains("ERROR unplugged"))
        assertTrue(text.contains("RF END total=1000"))
        assertTrue(text.endsWith("AUDIO END starve=2\n"))
    }

    @Test
    fun oversizedIndividualMessagesCannotOverflowBudget() {
        val log = DiagnosticLog(512, 80)
        log.add("x".repeat(100000))
        assertEquals(501, log.text().length)
    }
}
