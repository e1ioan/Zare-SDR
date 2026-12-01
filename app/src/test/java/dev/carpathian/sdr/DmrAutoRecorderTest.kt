package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DmrAutoRecorderTest {
    private val config = RadioConfig(438_475_000, 2_000_000)
    private val source = VoiceSource(IqClock("rx", "segment", config.sampleRate, config.frequencyHz), config.frequencyHz)
    private val receiver = ReceiverSettings(DemodMode.NFM)
    private fun empty() = VoiceCallEventBatch(emptyList(), 0, emptyList())
    private fun start(first: Long) = VoiceCallEventBatch(listOf(VoiceCallEvent(
        VoiceCallEventKind.START, VoiceCallEventReason.VALIDATED_VOICE, source, first, 0,
        VoiceCall(1, 1, 91, 1, VoicePrivacy.CLEAR, true, revision = 1, activityId = 1),
    )), 0, emptyList())

    private fun waitUntil(label: String, test: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!test()) {
            check(System.nanoTime() < end) { label }
            Thread.sleep(5)
        }
    }

    @Test
    fun typedBorrowedInputIsCopiedAndManualCaptureExcludesAutoInput() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("dmr-auto-iq", 0).edit().clear().commit()
        val dir = File(context.filesDir, "iq").apply { deleteRecursively(); mkdirs() }
        val pending = AtomicReference(start(73001))
        val eventReady = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val host = VoiceHost({ _, _, _ -> error("Recorder must not call decoder backend") })
        val recorder = DmrAutoRecorder(context, host,
            drainEvents = { if (eventReady.getAndSet(false)) pending.getAndSet(empty()) else empty() },
            beforeInput = {
                eventReady.set(true)
                if (first.getAndSet(false)) {
                    entered.countDown()
                    check(release.await(8, TimeUnit.SECONDS))
                }
            },
        )
        try {
            recorder.choose(2)
            val bytes = ByteArray(4032 * 4) { (it % 251).toByte() }
            val expected = bytes.copyOf()
            recorder.offer(BorrowedIqBlock(bytes, bytes.size, SampleFormat.CS16_LE, 73001), source, config, receiver)
            check(entered.await(8, TimeUnit.SECONDS))
            bytes.fill(0)
            release.countDown()
            waitUntil("typed recording") { recorder.recording }
            val oldManual = recorder.manualCapture(true)
            waitUntil("valid auto clip before manual capture") { dir.listFiles()!!.count { it.extension == "sigmf" } == 1 }
            val f = dir.listFiles()!!.single { it.extension == "sigmf" }
            val content = SigMfArchive.inspect(f)
            assertEquals(SampleFormat.CS16_LE, content.recording.format)
            assertEquals(73001L, content.recording.segments.single().globalIndex)
            val out = ByteArrayOutputStream()
            SigMfArchive.readBlocks(f, content) { _, b -> out.write(b.bytes, 0, b.byteCount); true }
            assertArrayEquals(expected, out.toByteArray())
            waitUntil("manual suspension idle") { !recorder.recording }
            val currentManual = recorder.manualCapture(true)
            recorder.manualCapture(false, oldManual)
            recorder.offer(BorrowedIqBlock(bytes, bytes.size, SampleFormat.CS16_LE, 77033), source, config, receiver)
            assertEquals(0L, recorder.queuedInputBytes)
            recorder.manualCapture(false, currentManual)
            pending.set(start(90000))
            recorder.offer(BorrowedIqBlock(expected, expected.size, SampleFormat.CS16_LE, 90000), source, config, receiver)
            waitUntil("recording resumed after manual capture") { recorder.recording }
            recorder.boundary("Stopped")
            waitUntil("second clip") { dir.listFiles()!!.count { it.extension == "sigmf" } == 2 }
        } finally {
            release.countDown()
            recorder.choose(0)
            waitUntil("recorder idle") { !recorder.recording && recorder.queuedInputBytes == 0L }
            host.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun allCallsContinuesAClearCallAfterItsStartEventWasDrained() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("dmr-auto-iq", 0).edit().clear().commit()
        val dir = File(context.filesDir, "iq").apply { deleteRecursively(); mkdirs() }
        val call = start(73001).events.single()
        val pending = AtomicReference(VoiceCallEventBatch(listOf(call), 0, listOf(call)))
        val host = VoiceHost({ _, _, _ -> error("No decoder work requested") })
        val recorder = DmrAutoRecorder(context, host, drainEvents = {
            pending.getAndUpdate { it.copy(events = emptyList()) }
        })
        try {
            recorder.choose(1)
            recorder.offer(BorrowedIqBlock(ByteArray(4032 * 4), 4032 * 4,
                SampleFormat.CS16_LE, 73001), source, config, receiver)
            waitUntil("clear call recording") { recorder.recording }
            recorder.choose(2)
            recorder.offer(BorrowedIqBlock(ByteArray(4032 * 4), 4032 * 4,
                SampleFormat.CS16_LE, 77033), source, config, receiver)
            waitUntil("All calls resumed the clear call") {
                dir.listFiles()!!.count { it.extension == "sigmf" } == 1 && recorder.recording
            }
            recorder.choose(0)
            waitUntil("resumed clip saved") {
                dir.listFiles()!!.count { it.extension == "sigmf" } == 2
            }
            assertTrue(dir.listFiles()!!.filter { it.extension == "sigmf" }.any {
                SigMfArchive.inspect(it).recording.segments.first().globalIndex == 77033L
            })
        } finally {
            recorder.choose(0)
            host.close()
        }
    }

    @Test
    fun queueOverflowInvalidatesBorrowedAndStaleQueuedEpochsWithoutPublishing() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("dmr-auto-iq", 0).edit().clear().commit()
        val dir = File(context.filesDir, "iq").apply { deleteRecursively(); mkdirs() }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val host = VoiceHost({ _, _, _ -> error("No decoder work requested") })
        val recorder = DmrAutoRecorder(context, host, drainEvents = { start(0) },
            beforeInput = { if (first.getAndSet(false)) { entered.countDown(); check(release.await(8, TimeUnit.SECONDS)) } })
        try {
            recorder.choose(2)
            val bytes = ByteArray(16384 * 4)
            fun send(first: Long) = recorder.offer(
                BorrowedIqBlock(bytes, bytes.size, SampleFormat.CS16_LE, first), source, config, receiver,
            )
            send(0)
            check(entered.await(8, TimeUnit.SECONDS))
            for (n in 1..64) send(n * 16384L)
            assertEquals(DmrAutoRecorder.MAX_QUEUED_BYTES, recorder.queuedInputBytes)
            send(65 * 16384L)
            assertEquals(0, recorder.mode.value)
            assertTrue(recorder.status.value.startsWith("Auto IQ stopped"))
            release.countDown()
            waitUntil("stale queue drained") { recorder.queuedInputBytes == 0L }
            assertTrue(dir.listFiles()!!.none { it.extension == "sigmf" })
            assertTrue(dir.listFiles()!!.none { it.extension == "partial" })
        } finally {
            release.countDown()
            recorder.choose(0)
            waitUntil("queue released") { recorder.queuedInputBytes == 0L && !recorder.recording }
            host.close()
            dir.deleteRecursively()
        }
    }
}
