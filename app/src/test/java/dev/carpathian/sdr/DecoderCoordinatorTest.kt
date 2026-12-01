package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.*
import org.junit.Test

class DecoderCoordinatorTest {
    private fun await(predicate: () -> Boolean) {
        val end = System.nanoTime() + 3_000_000_000
        while (!predicate() && System.nanoTime() < end) Thread.sleep(5)
        assertTrue(predicate())
    }

    @Test
    fun sourceTokensGapsAndHiddenPanelDoNotMixSources() {
        val events = CopyOnWriteArrayList<String>()
        val coordinator = DecoderCoordinator {
            object : PcmDecoder {
                override val id = "spy"
                override val sampleRate = 64000

                override fun open(emit: (DecoderOutput) -> Unit) =
                    object : DecoderSession {
                        override fun reset(clock: DecoderClock, reason: String) {
                            events += "reset:${clock.sourceFirstSample}"
                        }

                        override fun process(pcm: FloatArray, count: Int, firstSample: Long) {
                            events += "pcm:$firstSample"
                        }

                        override fun endOfInput() {
                            events += "eof"
                        }

                        override fun close() {
                            events += "close"
                        }
                    }
            }
        }
        coordinator.setEnabled(true)
        val first = coordinator.beginSource("USB")
        coordinator.offer(first, FloatArray(100), 100, 0, 64000)
        await { "pcm:0" in events }
        coordinator.gap(first, "Retune")
        coordinator.offer(first, FloatArray(100), 100, 100, 64000)
        await { "reset:100" in events }
        val second = coordinator.beginSource("IQ replay")
        coordinator.offer(first, FloatArray(100), 100, 9999, 64000)
        coordinator.offer(second, FloatArray(100), 100, 200, 64000)
        await { "pcm:200" in events }
        coordinator.finish(first)
        coordinator.finish(second)
        await { "eof" in events }
        assertFalse("pcm:9999" in events)
        coordinator.setEnabled(false)
        coordinator.close()
    }

    @Test
    fun failingPluginDoesNotPropagateToSourceAndCanBeDisabled() {
        val c = DecoderCoordinator {
            object : PcmDecoder {
                override val id = "bad"
                override val sampleRate = 64000

                override fun open(emit: (DecoderOutput) -> Unit): DecoderSession =
                    error("broken plugin")
            }
        }
        c.setEnabled(true)
        val token = c.beginSource("WAV")
        c.offer(token, FloatArray(8), 8, 0, 64000)
        await { c.state.value.status.contains("broken plugin") }
        c.setEnabled(false)
        assertFalse(c.state.value.enabled)
        c.close()
    }

    @Test
    fun sharedWindowOpensAtDetectionBeforePixelsAndHidingNeverStopsDecoding() {
        val processed = java.util.concurrent.atomic.AtomicInteger()
        val closed = java.util.concurrent.atomic.AtomicInteger()
        val c = DecoderCoordinator {
            object : PcmDecoder {
                override val id = "window-spy"
                override val sampleRate = 64000

                override fun open(emit: (DecoderOutput) -> Unit) =
                    object : DecoderSession {
                        override fun reset(clock: DecoderClock, reason: String) {}

                        override fun process(pcm: FloatArray, count: Int, firstSample: Long) {
                            processed.incrementAndGet()
                            if (firstSample == 0L || firstSample == 32L)
                                emit(
                                    DecoderOutput.Detected(
                                        "PD120",
                                        firstSample,
                                        64000,
                                        DecoderClock(64000, 64000, firstSample),
                                    )
                                )
                            else emit(DecoderOutput.Status("RECEIVING", "Receiving lines", 0.25f))
                        }

                        override fun close() {
                            closed.incrementAndGet()
                        }
                    }
            }
        }
        try {
            c.setEnabled(true)
            assertEquals(DecoderWindow.HIDDEN, c.state.value.window) // arming is not detection
            val token = c.beginSource("WAV", "/recordings/test.wav")
            c.offer(token, FloatArray(8), 8, 0, 64000)
            await { c.state.value.window == DecoderWindow.WINDOW }
            assertNull(c.state.value.image) // opens on validated VIS, before first pixel snapshot
            assertEquals("WAV", c.state.value.origin)
            assertEquals("/recordings/test.wav", c.state.value.sourcePath)
            val id = c.state.value.detectionId
            c.minimizeWindow()
            c.offer(token, FloatArray(8), 8, 8, 64000)
            await { c.state.value.progress == 0.25f }
            assertEquals(DecoderWindow.MINIMIZED, c.state.value.window)
            assertEquals(0, closed.get())
            assertTrue(c.wants(token))
            assertTrue(c.state.value.enabled)
            // Reopening and expanding are pure presentation operations.
            c.showWindow()
            c.maximizeWindow()
            assertEquals(DecoderWindow.MAXIMIZED, c.state.value.window)
            c.offer(token, FloatArray(8), 8, 16, 64000)
            await { processed.get() == 3 }
            assertEquals(DecoderWindow.MAXIMIZED, c.state.value.window)
            c.maximizeWindow()
            assertEquals(DecoderWindow.WINDOW, c.state.value.window)
            c.minimizeWindow()
            c.offer(token, FloatArray(8), 8, 24, 64000)
            await { processed.get() == 4 }
            assertEquals(DecoderWindow.MINIMIZED, c.state.value.window)
            // A new transmission auto-opens again; progress from the old one never does.
            c.offer(token, FloatArray(8), 8, 32, 64000)
            await { c.state.value.detectionId == id + 1 }
            assertEquals(DecoderWindow.WINDOW, c.state.value.window)
            c.maximizeWindow()
            val maximizedId = c.state.value.detectionId
            c.offer(token, FloatArray(8), 8, 0, 64000)
            await { c.state.value.detectionId == maximizedId + 1 }
            assertEquals(DecoderWindow.MAXIMIZED, c.state.value.window)
            c.saved("old image saved", id)
            assertEquals(
                "",
                c.state.value.saved,
            ) // stale save completion cannot label the next image
            c.setEnabled(false)
            assertFalse(c.wants(token))
            await { closed.get() == 1 }
        } finally {
            c.close()
        }
    }

    @Test
    fun liveDetectionUsesSameWindowAndPresentationSurvivesObserverDetachAndGaps() {
        val c = DecoderCoordinator {
            object : PcmDecoder {
                override val id = "live-window"
                override val sampleRate = 64000

                override fun open(emit: (DecoderOutput) -> Unit) =
                    object : DecoderSession {
                        override fun reset(clock: DecoderClock, reason: String) {}

                        override fun process(pcm: FloatArray, count: Int, firstSample: Long) {
                            emit(
                                DecoderOutput.Detected(
                                    "PD120",
                                    firstSample,
                                    64000,
                                    DecoderClock(64000, 64000, firstSample),
                                )
                            )
                        }

                        override fun close() {}
                    }
            }
        }
        try {
            c.setEnabled(true)
            val token = c.beginSource("RTL-SDR USB")
            c.offer(token, FloatArray(8), 8, 0, 64000)
            await { c.state.value.window == DecoderWindow.WINDOW }
            c.minimizeWindow()
            c.gap(token, "Retuned")
            // No Activity/Compose collector is needed to own this state or source.
            val recreatedObserver = c.state.value
            assertEquals(DecoderWindow.MINIMIZED, recreatedObserver.window)
            assertTrue(c.wants(token))
            assertEquals("Retuned", recreatedObserver.status)
            c.showWindow()
            assertEquals(DecoderWindow.WINDOW, c.state.value.window)
        } finally {
            c.close()
        }
    }

    @Test
    fun oldTerminalImageCannotPaintAnewDetectionWaitingForPixels() {
        val c = DecoderCoordinator {
            object : PcmDecoder {
                override val id = "ordered-window"
                override val sampleRate = 64000

                override fun open(emit: (DecoderOutput) -> Unit) =
                    object : DecoderSession {
                        override fun reset(clock: DecoderClock, reason: String) {}

                        override fun process(pcm: FloatArray, count: Int, firstSample: Long) {
                            val clock = DecoderClock(64000, 64000, 0)
                            emit(DecoderOutput.Detected("PD120", 0, 64000, clock))
                            emit(
                                DecoderOutput.Image(
                                    ImageSnapshot("PD120", 2, 2, 2, IntArray(4)),
                                    Disposition.COMPLETE,
                                    0,
                                    7,
                                    64000,
                                    sourceClock = clock,
                                )
                            )
                            emit(DecoderOutput.Detected("PD120", 8, 64000, clock))
                        }

                        override fun close() {}
                    }
            }
        }
        try {
            c.setEnabled(true)
            val token = c.beginSource("WAV")
            c.offer(token, FloatArray(16), 16, 0, 64000)
            await { c.state.value.detectionId == 2L }
            assertEquals(8L, c.state.value.detectedFirstTick)
            assertNull(c.state.value.image)
            assertEquals(DecoderWindow.WINDOW, c.state.value.window)
        } finally {
            c.close()
        }
    }

    @Test
    fun pd120AndPd180UseSamePopupStateAndControls() {
        val closed = java.util.concurrent.atomic.AtomicInteger()
        val c = DecoderCoordinator {
            object : PcmDecoder {
                override val id = "multi-pd"
                override val sampleRate = 64000

                override fun open(emit: (DecoderOutput) -> Unit) =
                    object : DecoderSession {
                        override fun reset(clock: DecoderClock, reason: String) {}

                        override fun process(pcm: FloatArray, count: Int, firstSample: Long) {
                            val mode = if (firstSample < 16) "PD120" else "PD180"
                            val start = if (firstSample < 16) 0L else 16L
                            val clock = DecoderClock(64000, 64000, 0)
                            if (firstSample == start)
                                emit(DecoderOutput.Detected(mode, start, 64000, clock))
                            emit(
                                DecoderOutput.Image(
                                    ImageSnapshot(mode, 4, 4, 2, IntArray(16)),
                                    Disposition.PROGRESS,
                                    start,
                                    firstSample + count,
                                    64000,
                                    "",
                                    clock,
                                )
                            )
                        }

                        override fun close() {
                            closed.incrementAndGet()
                        }
                    }
            }
        }
        try {
            c.setEnabled(true)
            val token = c.beginSource("WAV")
            c.offer(token, FloatArray(8), 8, 0, 64000)
            await { c.state.value.image?.frame?.mode == "PD120" }
            assertEquals(DecoderWindow.WINDOW, c.state.value.window)
            c.minimizeWindow()
            c.offer(token, FloatArray(8), 8, 8, 64000)
            await { c.state.value.image?.lastTick == 16L }
            assertEquals(DecoderWindow.MINIMIZED, c.state.value.window)
            c.offer(token, FloatArray(8), 8, 16, 64000)
            await { c.state.value.image?.frame?.mode == "PD180" }
            assertEquals("PD180", c.state.value.detectedMode)
            assertEquals(DecoderWindow.WINDOW, c.state.value.window)
            c.minimizeWindow()
            c.showWindow()
            c.maximizeWindow()
            assertEquals(DecoderWindow.MAXIMIZED, c.state.value.window)
            assertTrue(c.wants(token))
            assertEquals(0, closed.get())
        } finally {
            c.close()
        }
    }

    @Test
    fun completedPopupCanCloseWithoutStoppingAndNextDetectionReopensIt() {
        val closed = java.util.concurrent.atomic.AtomicInteger()
        val created = java.util.concurrent.atomic.AtomicInteger()
        val c = DecoderCoordinator {
            object : PcmDecoder {
                override val id = "close-window"
                override val sampleRate = 64000

                override fun open(emit: (DecoderOutput) -> Unit): DecoderSession {
                    created.incrementAndGet()
                    return object : DecoderSession {
                        override fun reset(clock: DecoderClock, reason: String) {}

                        override fun process(pcm: FloatArray, count: Int, firstSample: Long) {
                            val first = if (firstSample < 24) 0L else 24L
                            val clock = DecoderClock(64000, 64000, 0)
                            if (firstSample == 0L || firstSample == 24L)
                                emit(DecoderOutput.Detected("PD120", first, 64000, clock))
                            val done = firstSample in 8L..16L
                            emit(
                                DecoderOutput.Image(
                                    ImageSnapshot("PD120", 2, 2, if (done) 2 else 1, IntArray(4)),
                                    if (done) Disposition.COMPLETE else Disposition.PROGRESS,
                                    first,
                                    firstSample + count,
                                    64000,
                                    "",
                                    clock,
                                )
                            )
                        }

                        override fun close() {
                            closed.incrementAndGet()
                        }
                    }
                }
            }
        }
        try {
            c.openOrArm()
            assertTrue(c.state.value.enabled)
            assertEquals(DecoderWindow.HIDDEN, c.state.value.window)
            val token = c.beginSource("WAV")
            c.offer(token, FloatArray(8), 8, 0, 64000)
            await { c.state.value.image != null }
            c.offer(token, FloatArray(8), 8, 8, 64000)
            await { c.state.value.image?.disposition == Disposition.COMPLETE }
            val id = c.state.value.detectionId
            c.dismissWindow()
            assertEquals(DecoderWindow.DISMISSED, c.state.value.window)
            assertTrue(c.state.value.enabled)
            assertTrue(c.wants(token))
            assertEquals(0, closed.get())
            assertEquals(
                Disposition.COMPLETE,
                c.state.value.image?.disposition,
            ) // unsaved image retained
            c.offer(token, FloatArray(8), 8, 16, 64000)
            await { c.state.value.image?.lastTick == 24L }
            assertEquals(DecoderWindow.DISMISSED, c.state.value.window)
            c.openOrArm()
            assertEquals(DecoderWindow.WINDOW, c.state.value.window)
            assertEquals(id, c.state.value.detectionId)
            assertEquals(1, created.get()) // reopen doesn't restart decoding
            c.minimizeWindow()
            assertEquals(DecoderWindow.MINIMIZED, c.state.value.window)
            c.dismissWindow() // dismissing minimized indicator is separate from minimizing
            c.offer(token, FloatArray(8), 8, 24, 64000)
            await { c.state.value.detectionId == id + 1 }
            assertEquals(DecoderWindow.WINDOW, c.state.value.window)
            c.dismissWindow()
            c.offer(token, FloatArray(8), 8, 32, 64000)
            await { c.state.value.image?.lastTick == 40L }
            assertEquals(DecoderWindow.DISMISSED, c.state.value.window) // no progress-driven reopen
        } finally {
            c.close()
        }
    }

    @Test
    fun dismissalSurvivesSourceEndAndNewSourceUntilValidatedDetection() {
        val c = DecoderCoordinator {
            object : PcmDecoder {
                override val id = "close-source"
                override val sampleRate = 64000

                override fun open(emit: (DecoderOutput) -> Unit) =
                    object : DecoderSession {
                        override fun reset(clock: DecoderClock, reason: String) {}

                        override fun process(pcm: FloatArray, count: Int, firstSample: Long) {
                            emit(
                                DecoderOutput.Detected(
                                    "PD180",
                                    firstSample,
                                    64000,
                                    DecoderClock(64000, 64000, firstSample),
                                )
                            )
                        }

                        override fun close() {}
                    }
            }
        }
        try {
            c.openOrArm()
            val first = c.beginSource("USB")
            c.offer(first, FloatArray(8), 8, 0, 64000)
            await { c.state.value.window == DecoderWindow.WINDOW }
            c.dismissWindow()
            c.cancelSource(first)
            assertEquals(DecoderWindow.DISMISSED, c.state.value.window)
            val next = c.beginSource("WAV")
            assertEquals(DecoderWindow.DISMISSED, c.state.value.window)
            c.offer(next, FloatArray(8), 8, 0, 64000)
            await { c.state.value.window == DecoderWindow.WINDOW }
            c.dismissWindow()
            c.setEnabled(false)
            c.openOrArm()
            assertEquals(
                DecoderWindow.HIDDEN,
                c.state.value.window,
            ) // re-armed, waiting for a signal
        } finally {
            c.close()
        }
    }
}
