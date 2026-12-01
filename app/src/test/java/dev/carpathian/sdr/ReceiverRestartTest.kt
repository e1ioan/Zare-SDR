package dev.carpathian.sdr

import dev.carpathian.sdr.core.DemodMode
import dev.carpathian.sdr.core.RadioConfig
import dev.carpathian.sdr.core.ReceiverSettings
import dev.carpathian.sdr.core.StationPreset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ReceiverRestartTest {
    @Test
    fun decoderChannelRecallQueuesRestartUntilBothOwnersClose() = runBlocking {
        val checked = CompletableDeferred<Unit>()
        val oldUsbClosed = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val target = RadioConfig(446006250, 1024000, 0)
        val preset = StationPreset("dmr", "DMR", target, ReceiverSettings(DemodMode.NFM))
        var usbClosed = false
        var audioClosed = false
        lateinit var restart: Job
        val actions = ReceiverPresetActions(
            tune = { _, _ -> fail("Expected a receiver restart") },
            applyView = { fail("Expected a pending view") },
            pending = { events.add("pending") },
            stop = { events.add("stop") },
            launch = { config ->
                restart = launchAfterReceiverClose(
                    this,
                    current = { true },
                    closed = {
                        checked.complete(Unit)
                        if (usbClosed) oldUsbClosed.complete(Unit)
                        usbClosed && audioClosed
                    },
                    launch = {
                        assertEquals(target, config)
                        events.add("launch")
                    },
                    timeout = { fail("Receiver did not close") },
                )
            },
        )
        actions.restore(
            RadioState(running = true, config = target.copy(frequencyHz = 446193750)),
            preset,
            "Recalling channel",
            restartCenter = target.frequencyHz,
        )
        events.add("decoder selected")
        checked.await()
        assertEquals(listOf("stop", "pending", "decoder selected"), events)
        usbClosed = true
        oldUsbClosed.await()
        assertTrue(restart.isActive)
        assertFalse("launch" in events)
        audioClosed = true
        restart.join()
        assertEquals(listOf("stop", "pending", "decoder selected", "launch"), events)
    }

    @Test
    fun waitsForClosingReceiverBeforeLaunching() = runBlocking {
        val checked = CompletableDeferred<Unit>()
        val acquisitionOnly = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        var acquisitionClosed = false
        var audioClosed = false
        val restart =
            launchAfterReceiverClose(
                this,
                current = { true },
                closed = {
                    checked.complete(Unit)
                    if (acquisitionClosed && !audioClosed) acquisitionOnly.complete(Unit)
                    acquisitionClosed && audioClosed
                },
                launch = { events.add("launch") },
                timeout = { events.add("timeout") },
            )
        checked.await()
        acquisitionClosed = true
        acquisitionOnly.await()
        assertTrue(events.isEmpty())
        assertTrue(restart.isActive)
        audioClosed = true
        restart.join()
        assertEquals(listOf("launch"), events)
    }

    @Test
    fun cancelledRequestDoesNotLaunchAfterReceiverCloses() = runBlocking {
        val checked = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        var current = true
        var closed = false
        val restart =
            launchAfterReceiverClose(
                this,
                current = { current },
                closed = {
                    checked.complete(Unit)
                    closed
                },
                launch = { events.add("launch") },
                timeout = { events.add("timeout") },
            )
        checked.await()
        current = false
        closed = true
        restart.join()
        assertTrue(events.isEmpty())
    }
}
