package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import org.junit.Assert.*
import org.junit.Test

class IqDiagnosticsTextTest {
    @Test
    fun displaySeparatesLossCausesAndNeverFabricatesThreadCpuTiming() {
        val snapshot =
            PacketHost.Snapshot(
                iq =
                    IqInputStats(
                        rejectedInput = 3,
                        incompatible = 4,
                        queueOverflows = 5,
                        sourceGaps = 6,
                        worker = IqWorkerStats(crcFailures = 7, wallNanos = 2000, inputNanos = 1000),
                    )
            )
        val text = iqDiagnosticsText("AIS", snapshot)
        assertTrue(text.contains("Rejected input=3"))
        assertTrue(text.contains("incompatible rate/center=4"))
        assertTrue(text.contains("Queue overflow events=5"))
        assertTrue(text.contains("Clock gaps=6"))
        assertTrue(text.contains("CRC failures=7"))
        assertTrue(text.contains("Wall/input=2.000×"))
        assertTrue(text.contains("CPU/input=n/a"))
        assertFalse(text.contains("preamble phase candidates"))
    }
}
