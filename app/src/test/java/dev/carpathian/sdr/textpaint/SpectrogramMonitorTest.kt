package dev.carpathian.sdr.textpaint

import android.app.NotificationManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.room.Room
import dev.carpathian.sdr.DetectedTextClip
import dev.carpathian.sdr.SpectrogramTextAlerts
import dev.carpathian.sdr.SpectrogramTextMonitor
import dev.carpathian.sdr.SpectrogramTextNotices
import dev.carpathian.sdr.SpectrogramWavSaver
import dev.carpathian.sdr.channels.ChannelDatabase
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.signalid.SignalTimeRange
import dev.carpathian.sdr.core.spectrogram.FileSpectrogram
import dev.carpathian.sdr.core.textpaint.*
import dev.carpathian.sdr.library.LibraryRepository
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpectrogramMonitorTest {
    @get:Rule val ui = createEmptyComposeRule()

    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < end) Thread.sleep(5)
        assertTrue("Timed out waiting for monitor", condition())
    }

    private fun verifyLibraryReplay(
        context: Context,
        dir: File,
        archived: File,
        first: DetectedTextClip,
        hz: Long,
    ) {
        val info = WavFile.inspect(archived)
        assertEquals(first.frames.value, info.frames)
        assertEquals(8000, info.sampleRate)
        assertEquals(first.onset, info.receivedText?.onset)
        assertEquals(hz, info.receivedText?.hz)
        assertEquals("REPLAY", info.receivedText?.source)
        val bytes = ByteArray(info.dataBytes.toInt())
        RandomAccessFile(archived, "r").use {
            it.seek(info.dataOffset)
            it.readFully(bytes)
        }
        assertArrayEquals(first.file.readBytes(), bytes)
        // Open the saved file through the normal Library path and export/import under another
        // name.
        val db =
            Room.inMemoryDatabaseBuilder(context, ChannelDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        try {
            val repo = LibraryRepository(context.filesDir, db)
            runBlocking {
                repo.refresh()
                val row = db.library().all().single()
                assertEquals("145.500000 MHz - Spectro WAV", row.title)
                assertEquals("REPLAY", row.source)
                val view = FileSpectrogram.open(repo.playable(row.id))
                assertEquals(first.onset - 384, view.hint!!.first)
                val export = File(dir, "export.wav")
                export.outputStream().use { repo.export(row.id, it) }
                val copy = File(dir, "renamed.wav")
                export.inputStream().use { WavImport.copy(it, copy) }
                assertEquals(info, WavFile.inspect(copy))
                assertEquals(view.hint, FileSpectrogram.open(copy).hint)
                assertPlaysToEnd(copy, info.frames)
                WavPcmReader(copy).use { reader ->
                    reader.seekFrame(first.onset)
                    val pcm = FloatArray(2048)
                    assertEquals(2048, reader.read(pcm))
                    assertTrue(pcm.any { kotlin.math.abs(it) > .01 })
                }
            }
        } finally {
            db.close()
        }
    }

    private fun assertPlaysToEnd(wav: File, expected: Long) {
        val sink =
            object : PcmPlaybackOutput {
                override var playedFrames = 0L
                override val bufferFrames = 2048

                override fun write(pcm: FloatArray, offset: Int, count: Int): Int {
                    playedFrames += count
                    return count
                }

                override fun play() {}

                override fun pause() {}

                override fun flush() {
                    playedFrames = 0
                }

                override fun gain(value: Float) {}

                override fun close() {}
            }
        val player = WavPlayback(output = { sink })
        player.start(wav)
        await { !player.state.active }
        assertEquals(player.state.status, WavPhase.FINISHED, player.state.phase)
        assertEquals(8000, player.state.sampleRate)
        assertEquals(expected, sink.playedFrames)
    }

    @Test
    fun failedSaveDoesNotPublishAndALongCaptureSurvivesDismissal() {
        val context = RuntimeEnvironment.getApplication() as Context
        val audio = File(context.filesDir, "audio")
        val failure = AtomicReference<String?>(null)
        val saver = SpectrogramWavSaver { failure.set(it) }
        saver.configure(context)
        val hz = 145500000L
        val metadata = ReceivedTextWav(17000, hz, 1000000, "USB")
        fun clip(frames: Long): DetectedTextClip {
            val file = File.createTempFile("replay-test", ".pcm", context.cacheDir)
            RandomAccessFile(file, "rw").use { it.setLength(frames * 2) }
            return DetectedTextClip(file, hz, metadata.onset).also {
                it.finished.value = true
                it.frames.value = frames
            }
        }
        val broken = clip(18000)
        broken.frames.value++
        saver.save(broken, metadata)
        await { failure.get() != null }
        assertTrue(broken.file.isFile)
        assertTrue(audio.listFiles().orEmpty().isEmpty())
        broken.release()

        val limit = 8000L * 1800
        val long = clip(limit + 96)
        saver.save(long, metadata)
        long.release()
        await { long.saveStatus.value == "WAV saved to Library" }
        await { !long.file.exists() }
        val pieces =
            audio
                .listFiles()
                .orEmpty()
                .map { WavFile.inspect(it) }
                .sortedBy { it.receivedText!!.startedAt }
        assertEquals(listOf(limit, 96L), pieces.map { it.frames })
        assertEquals(listOf(17000L, 0L), pieces.map { it.receivedText!!.onset })
        assertEquals(
            1800000L,
            pieces.last().receivedText!!.startedAt - pieces.first().receivedText!!.startedAt,
        )
    }

    @Test
    fun earlyTapContinuesCaptureAndBoundariesIsolateTheNextTransmission() {
        val dir = Files.createTempDirectory("monitor-test").toFile()
        val unlocked = java.util.concurrent.atomic.AtomicBoolean(true)
        val monitor = SpectrogramTextMonitor { unlocked.get() }
        val hz = 145_500_000L
        val session = 1L
        val context = RuntimeEnvironment.getApplication() as Context
        val audioDir = File(context.filesDir, "audio")
        fun saved() = audioDir.listFiles { f -> f.extension == "wav" }.orEmpty()
        monitor.wavs.configure(context)
        assertFalse(monitor.wavs.enabled.value)
        monitor.wavs.setEnabled(true)
        val restored = SpectrogramTextMonitor()
        restored.wavs.configure(context)
        assertTrue(restored.wavs.enabled.value)
        assertNull(restored.ui.value.hz)
        val notices = context.getSystemService(NotificationManager::class.java)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        SpectrogramTextNotices.visible = true
        SpectrogramTextNotices.observe(context, scope, monitor)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        activity.get().setContent { MaterialTheme { SpectrogramTextAlerts(monitor) } }
        try {
            val target = PaintTarget.WAV
            val spec = target.preset(false)
            val plan = PaintPlan(TextRasterizer.render("W1AW", TextStyle.BLOCK, spec), target, spec)
            val file = File(dir, "w1aw.wav")
            PaintedFiles.write(file, plan, 0)
            val original = FloatArray(plan.frames.toInt())
            WavPcmReader(file).use { wav ->
                val b = FloatArray(2048)
                var used = 0
                while (true) {
                    val n = wav.read(b)
                    if (n == 0) break
                    b.copyInto(original, used, 0, n)
                    used += n
                }
            }
            val wave =
                FloatArray(original.size * 4 / 3) { i ->
                    val pos = i * .75
                    val lo = pos.toInt()
                    (original[lo] +
                            (original[minOf(lo + 1, original.lastIndex)] - original[lo]) *
                                (pos - lo))
                        .toFloat()
                }
            var position = 0L
            var epoch = 1L
            fun feed(
                data: FloatArray,
                from: Int = 0,
                until: Int = data.size,
                gap: Boolean = false,
            ) {
                val buf = FloatArray(1024)
                var i = from
                while (i < until) {
                    val n = minOf(buf.size, until - i)
                    data.copyInto(buf, 0, i, i + n)
                    monitor.offer(session, hz, epoch, 1, position, gap && i == from, buf, n)
                    position += n
                    i += n
                    Thread.sleep(2)
                }
            }
            monitor.arm(session, hz, dir, "REPLAY")
            feed(FloatArray(3 * 64000))
            feed(wave, until = 80000)
            await { monitor.ui.value.alert != null }
            val first = monitor.ui.value.alert!!
            ui.onNodeWithText("Possible spectrogram text · View").performClick()
            ui.onNodeWithText("Spectrogram").assertIsDisplayed()
            val initialFrames = first.frames.value
            assertSame(first, monitor.ui.value.viewer)
            assertTrue(first.onset >= 2 * 8000)
            assertFalse(first.finished.value)
            assertTrue(saved().isEmpty())
            monitor.wavs.setEnabled(false)
            feed(wave, from = 80000)
            feed(FloatArray(2 * 64000))
            await { first.finished.value }
            assertTrue(first.frames.value - initialFrames > 3 * 8000)
            val start = first.onset / 8.0
            val image = first.spectrum(SignalTimeRange(start, start + 500))!!
            assertTrue(image.centersMs.first() >= start)
            assertTrue(image.relativeDb.any { it > -3f })
            await { first.saveStatus.value == "WAV saved to Library" }
            verifyLibraryReplay(context, dir, saved().single(), first, hz)
            assertTrue(first.file.exists())
            assertNull(monitor.ui.value.alert)

            // A second transmission on the same channel re-arms without a receiver command.
            feed(wave)
            feed(FloatArray(2 * 64000))
            await { monitor.ui.value.alert?.finished?.value == true }
            val waiting = monitor.ui.value.alert!!
            // A discontinuity after the prior transmission invalidates all pre-gap samples.
            assertNull(waiting.saveStatus.value)
            assertEquals(1, saved().size)
            monitor.wavs.setEnabled(true)
            SpectrogramTextNotices.visible = false
            epoch++
            feed(wave, until = 80000, gap = true)
            await { monitor.ui.value.pending.size == 2 }
            val second = monitor.ui.value.pending.last()
            assertNotSame(first, second)
            assertTrue(second.onset in 0..9000)
            // Retuning closes the active capture even with an open viewer and pending alert.
            monitor.offer(session, hz + 12500, epoch, 1, position, false, FloatArray(64), 64)
            await { second.finished.value && monitor.ui.value.hz == null }
            assertSame(first, monitor.ui.value.viewer)
            await { second.saveStatus.value == "WAV saved to Library" }
            assertEquals(2, saved().size)
            await { notices.activeNotifications.any { it.tag == second.file.name } }
            val notice = notices.activeNotifications.single { it.tag == second.file.name }
            assertNull(notices.getNotificationChannel(notice.notification.channelId).sound)
            SpectrogramTextNotices.accept(
                monitor,
                shadowOf(notice.notification.contentIntent).savedIntent,
            )
            await { notices.activeNotifications.none { it.tag == second.file.name } }
            assertSame(second, monitor.ui.value.viewer)
            monitor.closeViewer()
            assertSame(waiting, monitor.ui.value.alert)
            monitor.dismissAlert(waiting)
            await { !first.file.exists() && !second.file.exists() }
            assertTrue(monitor.diagnostics, "queueDrops=0" in monitor.diagnostics)

            // Natural EOF drains already accepted PCM on a new receiver session.
            position = 0
            monitor.arm(session, hz, dir)
            feed(wave, until = 80000)
            await { monitor.ui.value.alert != null }
            val beforeLoss = monitor.ui.value.alert!!
            assertFalse(beforeLoss.finished.value)
            epoch++
            position += 64000
            feed(wave, until = 80000, gap = true)
            monitor.endSession(session, drain = true)
            await {
                monitor.ui.value.pending.size == 2 && monitor.ui.value.pending.last().finished.value
            }
            assertTrue(beforeLoss.finished.value)
            val afterLoss = monitor.ui.value.pending.last()
            assertTrue(afterLoss.onset < 9000)
            await {
                beforeLoss.saveStatus.value == "WAV saved to Library" &&
                    afterLoss.saveStatus.value == "WAV saved to Library"
            }
            assertEquals(4, saved().size)
            assertTrue(audioDir.listFiles().orEmpty().none { it.name.endsWith(".partial") })
            monitor.dismissAlert(beforeLoss)
            await { monitor.ui.value.alert?.finished?.value == true }
            monitor.dismissAlert(monitor.ui.value.alert!!)
            assertNull(monitor.ui.value.viewer)

            // The radio lock blocks new automatic recordings, as for SSTV.
            unlocked.set(false)
            position = 0
            monitor.arm(session, hz, dir)
            feed(wave, until = 80000)
            monitor.endSession(session, drain = true)
            await { monitor.ui.value.alert?.finished?.value == true }
            assertNull(monitor.ui.value.alert!!.saveStatus.value)
            monitor.dismissAlert(monitor.ui.value.alert!!)
            assertEquals(4, saved().size)
        } finally {
            activity.pause().stop().destroy()
            scope.cancel()
            SpectrogramTextNotices.visible = false
            monitor.endSession(session)
            dir.deleteRecursively()
        }
    }
}
