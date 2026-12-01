package dev.carpathian.sdr.core

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*
import org.junit.Test

class WavPlaybackTest {
    private fun await(test: () -> Boolean) {
        val end = System.nanoTime() + 3_000_000_000
        while (!test() && System.nanoTime() < end) Thread.sleep(2)
        assertTrue(test())
    }

    private class Sink(private val instant: Boolean) : PcmPlaybackOutput {
        val head = AtomicLong()
        val written = AtomicLong()
        val closed = AtomicBoolean(false)
        @Volatile var paused = false
        @Volatile var flushes = 0
        @Volatile var afterFlush = Float.NaN
        @Volatile var volume = 1f
        override val playedFrames
            get() = head.get()

        override val bufferFrames = 64

        override fun write(pcm: FloatArray, offset: Int, count: Int): Int {
            val capacity = (64 - (written.get() - head.get())).toInt().coerceAtLeast(0)
            val n = minOf(count, 17, capacity) // force partial nonblocking writes and backpressure
            if (n > 0) {
                if (flushes > 0 && afterFlush.isNaN()) afterFlush = pcm[offset]
                written.addAndGet(n.toLong())
                if (instant) head.addAndGet(n.toLong())
            }
            return n
        }

        override fun play() {
            paused = false
        }

        override fun pause() {
            paused = true
        }

        override fun flush() {
            head.set(0)
            written.set(0)
            afterFlush = Float.NaN
            flushes++
        }

        override fun gain(value: Float) {
            volume = value
        }

        override fun close() {
            closed.set(true)
        }
    }

    @Test
    fun partialWritesDrainToEofWithCorrectSourceClockAndOneCleanup() {
        val dir = Files.createTempDirectory("zare-play").toFile()
        try {
            for (rate in listOf(44100, 64000)) {
                val file = File(dir, "$rate.wav")
                file.writeBytes(wavFixture(rate, 1, ShortArray(rate / 10)))
                val sink = Sink(true)
                val done = CountDownLatch(1)
                val player =
                    WavPlayback(
                        {
                            assertEquals(rate, it)
                            sink
                        },
                        gain = { 0f },
                        changed = { if (it.phase == WavPhase.FINISHED) done.countDown() },
                    )
                player.start(file)
                assertTrue(done.await(3, TimeUnit.SECONDS))
                assertEquals(100L, player.state.positionMs)
                assertTrue(sink.closed.get())
                assertEquals(0f, sink.volume)
                assertFalse(player.state.active)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pauseSeekResumeStopAndRestartPreserveExclusiveOwnership() {
        val dir = Files.createTempDirectory("zare-play-controls").toFile()
        var current: WavPlayback? = null
        try {
            val file = File(dir, "clip.wav")
            val data = ShortArray(8000) { it.toShort() }
            file.writeBytes(wavFixture(8000, 1, data))
            val sink = Sink(false)
            val player = WavPlayback({ sink })
            current = player
            player.start(file)
            await { sink.written.get() == 64L }
            assertFailsWith<IllegalStateException> { player.start(file) }
            player.pause()
            await { player.state.phase == WavPhase.PAUSED }
            val count = sink.written.get()
            Thread.sleep(30)
            assertEquals(count, sink.written.get())
            player.seek(500)
            await { sink.flushes == 1 && player.state.positionMs == 500L }
            assertTrue(sink.paused)
            player.resume()
            await { sink.written.get() == 64L }
            assertEquals(data[4000] / 32768f, sink.afterFlush)
            player.stop("Test stop")
            await { !player.state.active }
            assertTrue(sink.closed.get())
            assertEquals("Test stop", player.state.status)
            val next = Sink(true)
            val p2 = WavPlayback({ next })
            p2.start(file)
            await { p2.state.phase == WavPhase.FINISHED }
            assertTrue(next.closed.get())
        } finally {
            current?.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun invalidFileOrOutputFailureEndsOnlyFileSessionAndReleasesSink() {
        val dir = Files.createTempDirectory("zare-play-error").toFile()
        try {
            val invalid = File(dir, "bad.wav")
            invalid.writeText("bad")
            var opened = false
            val bad =
                WavPlayback({
                    opened = true
                    Sink(true)
                })
            bad.start(invalid)
            await { bad.state.phase == WavPhase.ERROR }
            assertFalse(opened)
            val file = File(dir, "valid.wav")
            file.writeBytes(wavFixture())
            val closed = AtomicBoolean(false)
            val failure =
                object : PcmPlaybackOutput {
                    override val playedFrames = 0L
                    override val bufferFrames = 64

                    override fun write(pcm: FloatArray, offset: Int, count: Int): Int =
                        error("Device disconnected")

                    override fun play() {}

                    override fun pause() {}

                    override fun flush() {}

                    override fun gain(value: Float) {}

                    override fun close() {
                        closed.set(true)
                    }
                }
            val player = WavPlayback({ failure })
            player.start(file)
            await { player.state.phase == WavPhase.ERROR }
            assertTrue(closed.get())
            assertTrue(player.state.status.contains("Device disconnected"))
            player.clear()
            assertEquals(WavPhase.IDLE, player.state.phase)
            assertEquals("", player.state.path)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun shortClipPadsOnlyOutputUntilSinkCanStart() {
        val dir = Files.createTempDirectory("zare-wav-short").toFile()
        try {
            val file = File(dir, "short.wav")
            file.writeBytes(wavFixture(8000, 1, ShortArray(7) { 1234 }))
            var queued = 0L
            var head = 0L
            var closed = false
            val sink =
                object : PcmPlaybackOutput {
                    override val playedFrames
                        get() = head

                    override val bufferFrames = 64

                    override fun write(pcm: FloatArray, offset: Int, count: Int): Int {
                        val n = minOf(count, 64 - queued.toInt())
                        queued += n
                        if (queued == 64L) head = queued
                        return n
                    }

                    override fun play() {}

                    override fun pause() {}

                    override fun flush() {}

                    override fun gain(value: Float) {}

                    override fun close() {
                        closed = true
                    }
                }
            val player = WavPlayback({ sink })
            player.start(file)
            await { player.state.phase == WavPhase.FINISHED }
            assertTrue(closed)
            assertEquals(64L, queued)
            assertEquals(0L, player.state.durationMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun observerGetsOriginalPcmExactlyOnceBeforeGainWithoutPadding() {
        val dir = Files.createTempDirectory("decoder-wav-tap").toFile()
        try {
            val file = File(dir, "short.wav")
            val samples = ShortArray(7) { 1234 }
            file.writeBytes(wavFixture(44100, 1, samples))
            val observed = mutableListOf<Float>()
            val done = CountDownLatch(1)
            var natural = false
            var first = -1L
            var rate = 0
            val player =
                WavPlayback(
                    { Sink(true) },
                    gain = { 0f },
                    observe = {
                        object : PcmObserver {
                            override fun pcm(
                                samples: FloatArray,
                                count: Int,
                                firstSample: Long,
                                sampleRate: Int,
                            ) {
                                first = firstSample
                                rate = sampleRate
                                observed += samples.take(count)
                            }

                            override fun gap(reason: String) {
                                error("Unexpected gap")
                            }

                            override fun end(value: Boolean) {
                                natural = value
                                done.countDown()
                            }
                        }
                    },
                )
            player.start(file)
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertTrue(natural)
            assertEquals(0L, first)
            assertEquals(44100, rate)
            assertEquals(List(7) { 1234 / 32768f }, observed)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun observerSeekIsOrderedBeforeNewFilePositionAndCancellationIsNotEof() {
        val dir = Files.createTempDirectory("decoder-wav-seek").toFile()
        var player: WavPlayback? = null
        try {
            val file = File(dir, "clip.wav")
            file.writeBytes(wavFixture(8000, 1, ShortArray(8000)))
            val events = java.util.concurrent.CopyOnWriteArrayList<String>()
            val sink = Sink(false)
            val p =
                WavPlayback(
                    { sink },
                    observe = {
                        object : PcmObserver {
                            override fun pcm(
                                samples: FloatArray,
                                count: Int,
                                first: Long,
                                rate: Int,
                            ) {
                                events += "pcm:$first"
                            }

                            override fun gap(reason: String) {
                                events += "gap"
                            }

                            override fun end(natural: Boolean) {
                                events += "end:$natural"
                            }
                        }
                    },
                )
            player = p
            p.start(file)
            await { sink.written.get() == 64L }
            p.seek(500)
            await { "pcm:4000" in events }
            p.stop()
            await { "end:false" in events }
            assertTrue(events.indexOf("gap") < events.indexOf("pcm:4000"))
            assertEquals(1, events.count { it == "pcm:4000" })
        } finally {
            player?.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun brokenPcmObserverCannotStopFileAudio() {
        val dir = Files.createTempDirectory("decoder-wav-failure").toFile()
        try {
            val file = File(dir, "clip.wav")
            file.writeBytes(wavFixture(8000, 1, ShortArray(100)))
            val player =
                WavPlayback(
                    { Sink(true) },
                    observe = {
                        object : PcmObserver {
                            override fun pcm(
                                samples: FloatArray,
                                count: Int,
                                first: Long,
                                rate: Int,
                            ) {
                                error("Decoder tap failed")
                            }

                            override fun gap(reason: String) {}

                            override fun end(natural: Boolean) {
                                error("Decoder cleanup failed")
                            }
                        }
                    },
                )
            player.start(file)
            await { player.state.phase == WavPhase.FINISHED }
        } finally {
            dir.deleteRecursively()
        }
    }
}
