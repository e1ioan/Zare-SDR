package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import org.junit.Assert.*
import org.junit.Test

class RecoveryCoordinatorTest {
    private fun await(predicate: () -> Boolean) {
        val end = System.nanoTime() + 3_000_000_000
        while (!predicate() && System.nanoTime() < end) Thread.sleep(5)
        assertTrue(predicate())
    }

    @Test
    fun scopeAndFrameRemainSeparateAndUserScopeChoicePersists() {
        val c = DecoderCoordinator {
            object : PcmDecoder {
                override val id = "scope-spy"
                override val sampleRate = 16000

                override fun open(emit: (DecoderOutput) -> Unit) =
                    object : DecoderSession {
                        override fun reset(clock: DecoderClock, reason: String) {}

                        override fun process(pcm: FloatArray, count: Int, firstSample: Long) {
                            val clock = DecoderClock(16000, 16000, 0)
                            if (firstSample == 0L)
                                emit(DecoderOutput.Detected("Robot36", 0, 16000, clock))
                            emit(
                                DecoderOutput.Image(
                                    ImageSnapshot(
                                        "Robot36",
                                        2,
                                        2,
                                        2,
                                        IntArray(4) { 0xffaabbcc.toInt() },
                                    ),
                                    Disposition.PROGRESS,
                                    0,
                                    firstSample + count,
                                    16000,
                                    sourceClock = clock,
                                    kind = ImageKind.RECOVERY_SCOPE,
                                )
                            )
                            if (firstSample > 0 && firstSample < 100)
                                emit(
                                    DecoderOutput.Image(
                                        ImageSnapshot(
                                            "Robot36",
                                            2,
                                            2,
                                            2,
                                            IntArray(4) { 0xff334455.toInt() },
                                        ),
                                        Disposition.PROGRESS,
                                        0,
                                        firstSample + count,
                                        16000,
                                        sourceClock = clock,
                                    )
                                )
                        }

                        override fun close() {}
                    }
            }
        }
        try {
            c.setEnabled(true)
            val token = c.beginSource("WAV")
            c.offer(token, FloatArray(8), 8, 0, 16000)
            await {
                c.state.value.recoveryImage != null && c.state.value.window == DecoderWindow.WINDOW
            }
            assertNull(c.state.value.image)
            c.offer(token, FloatArray(8), 8, 8, 16000)
            await { c.state.value.image != null }
            assertTrue(c.state.value.liveScope)
            c.showScope(false)
            assertEquals(ImageKind.FRAME, c.state.value.visibleImage?.kind)
            c.showScope(true)
            c.dismissWindow()
            c.offer(token, FloatArray(8), 8, 16, 16000)
            await { c.state.value.image?.lastTick == 24L }
            assertTrue(c.state.value.liveScope)
            assertEquals(ImageKind.RECOVERY_SCOPE, c.state.value.visibleImage?.kind)
            assertEquals(DecoderWindow.DISMISSED, c.state.value.window)
            c.showScope(false)
            assertEquals(ImageKind.FRAME, c.state.value.visibleImage?.kind)
            val second = c.beginSource("Another WAV", "/other.wav")
            c.offer(second, FloatArray(8), 8, 100, 16000)
            await { c.state.value.recoveryImage?.lastTick == 108L }
            assertEquals("WAV", c.state.value.origin)
            c.showScope(true)
            assertEquals("Another WAV", c.state.value.visibleOrigin)
            assertEquals("/other.wav", c.state.value.visibleSourcePath)
            c.showScope(false)
            assertEquals("WAV", c.state.value.visibleOrigin)
            c.selectMode(SstvMode.ROBOT72)
            assertEquals(SstvMode.ROBOT72, c.state.value.mode)
            assertTrue(c.wants(second))
            assertTrue(c.state.value.enabled)
        } finally {
            c.close()
        }
    }

    @Test
    fun allSupportedModesStayContinuousAcrossFrameProgressCompletionAndNewHeaders() {
        for (mode in SstvMode.entries.filter { it != SstvMode.AUTO }.map { it.label }) {
            val c = DecoderCoordinator {
                object : PcmDecoder {
                    override val id = "continuous-spy"
                    override val sampleRate = 16000

                    override fun open(emit: (DecoderOutput) -> Unit) =
                        object : DecoderSession {
                            override fun reset(clock: DecoderClock, reason: String) {}

                            override fun close() {}

                            override fun process(pcm: FloatArray, count: Int, firstSample: Long) {
                                val clock = DecoderClock(16000, 16000, 0)
                                val first = if (firstSample >= 32) 32L else 0L
                                if (firstSample == 0L || firstSample == 32L)
                                    emit(DecoderOutput.Detected(mode, first, 16000, clock))
                                val frame = ImageSnapshot(mode, 2, 2, 2, IntArray(4))
                                emit(
                                    DecoderOutput.Image(
                                        frame,
                                        if (firstSample == 16L) Disposition.COMPLETE
                                        else Disposition.PROGRESS,
                                        first,
                                        firstSample + count,
                                        16000,
                                        sourceClock = clock,
                                    )
                                )
                                emit(
                                    DecoderOutput.Image(
                                        frame,
                                        Disposition.PROGRESS,
                                        0,
                                        firstSample + count,
                                        16000,
                                        sourceClock = clock,
                                        kind = ImageKind.RECOVERY_SCOPE,
                                    )
                                )
                            }
                        }
                }
            }
            try {
                assertTrue(c.state.value.liveScope)
                c.setEnabled(true)
                val token = c.beginSource("USB")
                for (first in listOf(0L, 8L, 16L, 24L)) {
                    c.offer(token, FloatArray(8), 8, first, 16000)
                    await { c.state.value.recoveryImage?.lastTick == first + 8 }
                    assertTrue("$mode unexpectedly left continuous view", c.state.value.liveScope)
                }
                c.showScope(false)
                c.offer(token, FloatArray(8), 8, 32, 16000)
                await {
                    c.state.value.detectedFirstTick == 32L && c.state.value.image?.lastTick == 40L
                }
                assertFalse(
                    c.state.value.liveScope
                ) // a header also preserves an explicit Image choice
                c.dismissWindow()
                c.offer(token, FloatArray(8), 8, 40, 16000)
                await { c.state.value.recoveryImage?.lastTick == 48L }
                assertEquals(DecoderWindow.DISMISSED, c.state.value.window)
                c.selectMode(SstvMode.PD120)
                assertTrue(c.state.value.liveScope) // a new mode starts continuous recovery
                assertTrue(c.wants(token))
            } finally {
                c.close()
            }
        }
    }
}
