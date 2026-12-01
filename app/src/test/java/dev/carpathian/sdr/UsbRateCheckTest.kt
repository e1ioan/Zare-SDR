package dev.carpathian.sdr

import org.junit.Assert.assertTrue
import org.junit.Test

class UsbRateCheckTest {
    private val baseline = RateCheckPoint(UsbLoss(12, 9, 2, 7), longArrayOf(0, 4, 1), 10_000_000, 5)
    private val stop =
        baseline.copy(pool = longArrayOf(42, 4, 1), wallNs = 60_010_000_000, cpuMs = 90_005)

    private fun line(
        end: RateCheckPoint,
        start: RateCheckPoint? = baseline,
        failed: Boolean = false,
    ) = rateCheckLine("receiver", 2_048_000, start, end, failed)

    @Test
    fun readyIsTheBaselineAndCpuUsesOneCoreAsOneHundredPercent() {
        val text = line(stop)
        assertTrue(text.contains("2.048 MS/s: PASS"))
        assertTrue(text.contains("droppedComplex=0 sourceGapComplex=0"))
        assertTrue(text.contains("avgCPU=150.0% elapsedMs=60000"))
    }

    @Test
    fun everyObservedLossAndIncompleteSessionFails() {
        for (loss in
            listOf(
                UsbLoss(13, 9, 2, 7),
                UsbLoss(12, 10, 2, 7),
                UsbLoss(12, 9, 3, 7),
                UsbLoss(12, 9, 2, 8),
            )) {
            assertTrue(line(stop.copy(source = loss)).contains("FAIL"))
        }
        for (pool in
            listOf(null, longArrayOf(0, 4, 1), longArrayOf(42, 5, 1), longArrayOf(42, 4, 2))) {
            assertTrue(line(stop.copy(pool = pool)).contains("FAIL"))
        }
        assertTrue(line(stop, null).contains("FAIL"))
        assertTrue(line(stop, failed = true).contains("FAIL"))
    }

    @Test
    fun rtlReportsObservableLossAndLabelsTheHardwareCounterUnavailable() {
        val usb = UsbLoss(1, null, null, 0)
        val text = line(stop.copy(source = usb), baseline.copy(source = usb))
        assertTrue(text.contains("PASS"))
        assertTrue(text.contains("sourceGapComplex=unobservable"))
    }
}
