package dev.carpathian.sdr

import android.hardware.usb.UsbManager
import dev.carpathian.sdr.core.*
import java.io.DataOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class RecordingPlaybackTest {
    @get:Rule val temp = TemporaryFolder()

    private val center = 438_475_000L

    @Test
    fun libraryIdentifyQueuesIqWithoutUsbOrDecoderAndDoesNotOpenOverOldSource() {
        val app = RuntimeEnvironment.getApplication()
        val file = clip()
        RadioService.signalId.workspace.close()
        try {
            assertTrue(app.getSystemService(UsbManager::class.java).deviceList.isEmpty())
            val source = openRecordedIq(file)
            assertEquals(center + 12_500, source.replayConfig.frequencyHz + source.replayOffsetHz)
            RadioService.replay(app, source, null, identifySignal = true)
            assertTrue(RadioService.protectsRecording(file.canonicalPath, "IQ"))
            assertEquals(
                RadioService::class.java.name,
                shadowOf(app).nextStartedService.component!!.className,
            )
            assertNull(shadowOf(app).nextStartedActivity)
            assertNull(RadioService.selection.active.value)
            assertNull(RadioService.signalId.workspace.entry.value)
        } finally {
            RadioService.stop()
            RadioService.signalId.workspace.close()
        }
        assertFalse(RadioService.protectsRecording(file.canonicalPath, "IQ"))
    }

    private fun clip(rate: Int = 2_000_000, hz: Long = center, offset: Int = 12_500): File =
        temp.newFile("capture.sigmf").apply {
            outputStream().use { out ->
                SigMfArchive.write(
                    out,
                    8,
                    SampleFormat.CS16_LE,
                    rate,
                    "fixture",
                    "test",
                    ReceiverSettings(DemodMode.NFM),
                    offset,
                ) { writer ->
                    writer.write(BorrowedIqBlock(ByteArray(32), 32, SampleFormat.CS16_LE, 120), hz)
                }
            }
        }

    @Test
    fun libraryDmrQueuesOnlyFilePlaybackWithoutUsbAndStopCancelsIt() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(app.getSystemService(UsbManager::class.java).deviceList.isEmpty())
        val file = clip()
        try {
            RadioService.replay(app, openRecordedIq(file), "DMR")
            assertTrue(RadioService.protectsRecording(file.canonicalPath, "IQ"))
            assertEquals(
                RadioService::class.java.name,
                shadowOf(app).nextStartedService.component!!.className,
            )
            assertNull(shadowOf(app).nextStartedService)
            assertNull(shadowOf(app).nextStartedActivity)
            assertNull(RadioService.selection.active.value)
        } finally {
            RadioService.stop()
        }
        assertFalse(RadioService.protectsRecording(file.canonicalPath, "IQ"))
        assertNull(RadioService.selection.active.value)
    }

    @Test
    fun libraryWideAdsbQueuesTheActualFileWithNoUsbDevice() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(app.getSystemService(UsbManager::class.java).deviceList.isEmpty())
        val file = clip(5_120_000, 1_090_000_000L, 0)
        val source = openRecordedIq(file)
        val replay = source.forPlayback("ADSB", ReceiverSettings.DEFAULT, null)
        assertEquals(RadioConfig(1_090_000_000L, 5_120_000), replay.replayConfig)
        try {
            RadioService.replay(app, source, "ADSB")
            assertTrue(RadioService.protectsRecording(file.canonicalPath, "IQ"))
            assertEquals(
                RadioService::class.java.name,
                shadowOf(app).nextStartedService.component!!.className,
            )
            assertNull(shadowOf(app).nextStartedActivity)
        } finally {
            RadioService.stop()
        }
    }

    @Test
    fun activeRecordingKeepsItsDecoderWhenTheRadioScreenUpdates() {
        val source = openRecordedIq(clip()).forPlayback("DMR", ReceiverSettings.DEFAULT, null)
        val state =
            RadioState(
                running = true,
                replay = true,
                pooledIq = true,
                config = source.replayConfig,
                channelOffsetHz = source.replayOffsetHz,
                iqFormat = source.capabilities.sampleFormat,
                receiver = source.replayReceiver!!,
                sourceCapabilities = source.capabilities,
            )
        val owner = DecoderSelection(mapOf("DMR" to DecoderSwitch({ false }, {})))
        owner.preparePlayback("DMR")
        owner.receiverChanged(state.decoderTuning(), sourceStarted = true)
        owner.receiverChanged(
            state.activeOrDraftDecoderTuning { error("Draft used during IQ replay") }
        )
        val tuning = owner.snapshot()!!.tuning!!
        assertEquals("DMR", owner.active.value)
        assertEquals(SampleFormat.CS16_LE, tuning.format)
        assertEquals(2_000_000, tuning.sampleRate)
        assertEquals(center, tuning.centerHz)
        assertEquals(center + 12_500, tuning.frequencyHz)
        assertTrue(tuning.pooledIq)
    }

    @Test
    fun legacyIqWithoutAModeUsesSelectedDemodulatorAndKeepsRecordedGainAndClock() {
        val file = temp.newFile("legacy.asdriq")
        val config = RadioConfig(center, 1_024_000, 14)
        DataOutputStream(file.outputStream()).use {
            ReferenceIq.writeHeader(it, IqMetadata(config, 0, 1, false))
            it.write(byteArrayOf(10, 11))
        }
        val raw = openRecordedIq(file)
        assertSame(raw, raw.forPlayback(null, ReceiverSettings.DEFAULT, null))
        val dmr = raw.forPlayback("DMR", ReceiverSettings(DemodMode.WFM), null)
        assertEquals(DemodMode.NFM, dmr.replayReceiver!!.mode)
        assertEquals(config, dmr.replayConfig)
        assertEquals(SampleFormat.CU8, dmr.capabilities.sampleFormat)
        var count = 0
        AcquisitionSession(dmr, config, receiverInput(dmr))
            .stream(
                object : AcquisitionSession.Listener {
                    override fun onReady(description: String) = Unit

                    override fun onBlock(block: BorrowedIqBlock) {
                        count += block.complexCount
                    }
                }
            )
        assertEquals(1, count)
    }

    @Test
    fun incompatibleFileFailsBeforeAnyServiceOrUsbStart() {
        val app = RuntimeEnvironment.getApplication()
        val file = clip()
        assertThrows(IllegalArgumentException::class.java) {
            RadioService.replay(app, openRecordedIq(file), "ADSB")
        }
        assertNull(shadowOf(app).nextStartedService)
        assertNull(shadowOf(app).nextStartedActivity)
        assertFalse(RadioService.protectsRecording(file.canonicalPath, "IQ"))
    }
}
