package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ChannelRecallTest {
    private class Host(val radio: RadioController) : ChannelRecallHost {
        override var busy = false
        override var wavActive = false
        val effects = mutableListOf<String>()
        var result: StationPreset? = null

        override fun currentPreset() =
            StationPreset(
                "current",
                "Current",
                radio.state.value.config,
                radio.state.value.receiver,
            )

        override fun beforeApply(channel: Channel, preset: StationPreset) {
            effects += "before"
        }

        override fun configure(settings: ReceiverSettings) {
            effects += "configure"
        }

        override suspend fun restore(current: RadioState, preset: StationPreset, decoder: String?) {
            effects += "restore"
        }

        override fun applied(channel: Channel, preset: StationPreset) {
            result = preset
            effects += "applied"
        }
    }

    private val channel =
        Channel(
            "test",
            "Local",
            146520000,
            DemodMode.NFM,
            12500,
            squelchDbfs = -72,
            sampleRate = 2048000,
        )

    @Test
    fun zoneRecallCanChangeReceiverTuneAndActivateItsSavedDecoder() = runBlocking {
        val radio = RadioController()
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("zone-recall", 0)
        val saved = channel.copy(decoder = "APRS")
        radio.mutable.value = radio.state.value.copy(
            running = true,
            config = radio.state.value.config.copy(sampleRate = saved.sampleRate!!),
        )
        var enabled = false
        val selection = DecoderSelection(mapOf("APRS" to DecoderSwitch({ enabled }, { enabled = it })))
        val recall = ChannelRecall(radio, selection)
        radio.cancelChannelActions = { recall.cancel() }
        selection.onExplicitChange = { radio.cancelChannelWork("Decoder selection changed") }
        val state = Host(radio)
        val tunes = mutableListOf<Long>()
        val actions = ReceiverPresetActions(
            tune = { hz, force -> tunes += hz; radio.selectFrequency(hz, force) },
            applyView = {},
            pending = { fail("Expected a live tune") },
            stop = { fail("Unexpected receiver restart") },
            launch = { fail("Unexpected receiver launch") },
        )
        val host = object : ChannelRecallHost by state {
            override fun configure(settings: ReceiverSettings) =
                radio.configureUserReceiver(settings, prefs)

            override suspend fun restore(current: RadioState, preset: StationPreset, decoder: String?) =
                actions.restore(current, preset, "Recalling channel")
        }
        val adjacent = saved.copy(id = "next", freqHz = saved.freqHz + 12500, decoder = null)
        for (c in listOf(saved, adjacent, saved)) {
            val receipt = recall.apply(context, prefs, c, host)
            assertEquals(c.id, receipt.channel.id)
            assertEquals(c.freqHz, state.result?.radio?.frequencyHz)
            assertEquals(c.decoder, selection.active.value)
            assertEquals(c.decoder != null, enabled)
        }
        assertEquals(listOf(saved.freqHz, adjacent.freqHz, saved.freqHz), tunes)
        assertTrue(radio.channelCommandRevision.get() > 0)
    }

    @Test
    fun aDifferentTuneWhileRecallIsSuspendedCancelsItQuietly() = runBlocking {
        val radio = RadioController()
        val context = RuntimeEnvironment.getApplication()
        val recall = ChannelRecall(radio, DecoderSelection(emptyMap()))
        radio.cancelChannelActions = { recall.cancel() }
        val state = Host(radio)
        val restoring = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val host = object : ChannelRecallHost by state {
            override suspend fun restore(current: RadioState, preset: StationPreset, decoder: String?) {
                restoring.complete(Unit)
                resume.await()
            }
        }
        val result = async {
            runCatching { recall.apply(context, context.getSharedPreferences("r", 0), channel, host) }
        }
        restoring.await()
        radio.selectFrequency(channel.freqHz + 25000)
        resume.complete(Unit)
        assertTrue(result.await().exceptionOrNull() is CancellationException)
        assertNull(state.result)
    }

    @Test
    fun manualRecallPreservesSettingsAndPerChannelStep() = runBlocking {
        val radio = RadioController()
        val host = Host(radio)
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("recall", 0)
        prefs.edit().putLong("channelStepV1:test", 6250).commit()
        val result =
            ChannelRecall(radio, DecoderSelection(emptyMap())).apply(context, prefs, channel, host)
        assertEquals(channel.freqHz, result.preset.radio.frequencyHz)
        assertEquals(2048000, result.preset.radio.sampleRate)
        assertEquals(12500, result.preset.receiver.nfmBandwidthHz)
        assertEquals(-72, result.preset.receiver.squelchDbfs)
        assertEquals(6250L, result.preset.step)
        assertEquals(listOf("before", "configure", "restore", "applied"), host.effects)
    }

    @Test
    fun explicitRestartRecallsDecoderThenBindsActualSourceAndLaterRetuneDisablesIt() = runBlocking {
        val radio = RadioController()
        val host = Host(radio)
        var enabled = false
        val selection =
            DecoderSelection(mapOf("RDS" to DecoderSwitch({ enabled }, { enabled = it })))
        val tuning = DecoderTuning(100_000_000, 1_024_000, DemodMode.WFM)
        selection.setEnabled("RDS", true, tuning)
        selection.sourceStopped()
        assertNull(selection.active.value)
        assertFalse(enabled)
        val saved =
            channel.copy(
                freqHz = 100_000_000,
                mode = DemodMode.WFM,
                bandwidthHz = 200_000,
                decoder = "RDS",
            )
        val context = RuntimeEnvironment.getApplication()
        ChannelRecall(radio, selection)
            .apply(
                context,
                context.getSharedPreferences("restart", 0),
                saved,
                host,
                forReceiverStart = true,
            )
        assertTrue(enabled)
        assertTrue(selection.snapshot()!!.pendingSource)
        // UI changes while USB permission/startup is pending must not erase the queued decoder.
        selection.receiverChanged(tuning.copy(frequencyHz = 90_000_000))
        assertTrue(enabled)
        // The real device may use a different supported hardware rate/format.
        val actual =
            tuning.copy(sampleRate = 2_000_000, format = SampleFormat.CS16_LE, pooledIq = true)
        selection.receiverChanged(actual, sourceStarted = true)
        assertTrue(enabled)
        assertFalse(selection.snapshot()!!.pendingSource)
        selection.receiverChanged(actual.copy(frequencyHz = 101_000_000, centerHz = 101_000_000))
        assertFalse(enabled)
        assertNull(selection.active.value)
    }

    @Test
    fun restartRecallRefusesAnAlreadyRunningReceiverBeforeEffects() = runBlocking {
        val radio = RadioController()
        radio.mutable.value = radio.state.value.copy(running = true)
        val host = Host(radio)
        val context = RuntimeEnvironment.getApplication()
        assertTrue(
            runCatching {
                    ChannelRecall(radio, DecoderSelection(emptyMap()))
                        .apply(
                            context,
                            context.getSharedPreferences("restart", 0),
                            channel,
                            host,
                            forReceiverStart = true,
                        )
                }
                .isFailure
        )
        assertTrue(host.effects.isEmpty())
    }

    @Test
    fun startDefaultsRequireMatchingSavedChannelAndDoNotReplaceAnExplicitDecoder() {
        val saved = channel.copy(decoder = "DMR")
        val catalog = ChannelCatalog(channels = listOf(saved), ready = true)
        assertEquals(
            saved,
            savedChannelForReceiverStart(catalog, saved.id, saved.freqHz, saved.mode, null),
        )
        assertNull(
            savedChannelForReceiverStart(catalog, saved.id, saved.freqHz + 1, saved.mode, null)
        )
        assertNull(
            savedChannelForReceiverStart(catalog, saved.id, saved.freqHz, DemodMode.AM, null)
        )
        assertNull(
            savedChannelForReceiverStart(catalog, saved.id, saved.freqHz, saved.mode, "APRS")
        )
        assertNull(
            savedChannelForReceiverStart(
                catalog.copy(ready = false),
                saved.id,
                saved.freqHz,
                saved.mode,
                null,
            )
        )
        val duplicate = catalog.copy(channels = listOf(saved, saved.copy(id = "other")))
        assertNull(savedChannelForReceiverStart(duplicate, null, saved.freqHz, saved.mode, null))
        assertEquals(
            saved,
            savedChannelForReceiverStart(duplicate, saved.id, saved.freqHz, saved.mode, null),
        )
    }

    @Test
    fun busyOrWavRejectBeforeAnyEffects() = runBlocking {
        val radio = RadioController()
        val host = Host(radio)
        val context = RuntimeEnvironment.getApplication()
        val recall = ChannelRecall(radio, DecoderSelection(emptyMap()))
        host.busy = true
        assertTrue(
            runCatching {
                    recall.apply(context, context.getSharedPreferences("r", 0), channel, host)
                }
                .isFailure
        )
        host.busy = false
        host.wavActive = true
        assertTrue(
            runCatching {
                    recall.apply(context, context.getSharedPreferences("r", 0), channel, host)
                }
                .isFailure
        )
        assertTrue(host.effects.isEmpty())
    }

    @Test
    fun m17RecallLoadsOnlyTheChannelReferenceAndRetainsMissingLinks() = runBlocking {
        val radio = RadioController()
        val context = RuntimeEnvironment.getApplication()
        val p = dev.carpathian.sdr.core.decoders.M17KeyProfile.AES_192
        val payload = ByteArray(24) { 99 }
        val selection =
            DecoderSelection(
                mapOf(
                    "M17" to
                        DecoderSwitch({ M17Runtime.state.value.enabled }, M17Runtime::setEnabled)
                )
            )
        val recall =
            ChannelRecall(radio, selection) { _, id ->
                require(id == "mine")
                DmrSavedKey(id, "Fixture", 0, p.vaultId) to payload
            }
        try {
            for (id in listOf("mine", "missing", null)) {
                val receipt =
                    recall.apply(
                        context,
                        context.getSharedPreferences("r", 0),
                        channel.copy(decoder = "M17", dmrKeyRef = id),
                        Host(radio),
                        forReceiverStart = true,
                    )
                assertEquals(id, receipt.channel.dmrKeyRef)
                assertEquals(id, M17Runtime.state.value.keyRef)
                assertEquals(id == "missing", M17Runtime.state.value.keyMissing)
                if (id == "mine") {
                    val owner = Any()
                    M17Runtime.bind(owner, M17Runtime.ticket, "live", channel.freqHz)
                    assertEquals(p, M17Runtime.selectedProfile(owner))
                    assertTrue(payload.all { it == 0.toByte() })
                }
            }
        } finally {
            M17Runtime.setEnabled(false)
        }
    }

    @Test
    fun missingSavedKeyAllowsDmrMetadataOnRecall() = runBlocking {
        val radio = RadioController()
        var selected = false
        val selection =
            DecoderSelection(mapOf("DMR" to DecoderSwitch({ selected }, { selected = it })))
        val saved = channel.copy(decoder = "DMR", dmrKeyRef = "key-from-other-installation")
        val context = RuntimeEnvironment.getApplication()
        val receipt =
            ChannelRecall(radio, selection)
                .apply(
                    context,
                    context.getSharedPreferences("recall", 0),
                    saved,
                    Host(radio),
                    forReceiverStart = true,
                )
        assertTrue(selected)
        assertEquals(saved.dmrKeyRef, receipt.channel.dmrKeyRef)
        assertNotNull(radio.dmr.keyError.value)
    }

    @Test
    fun cancelledKeyPreparationCannotApplyAndWipesTemporaryBytes() = runBlocking {
        val radio = RadioController()
        val host = Host(radio)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val bytes = ByteArray(32) { 7 }
        val recall =
            ChannelRecall(radio, DecoderSelection(emptyMap())) { _, _ ->
                entered.complete(Unit)
                release.await()
                DmrSavedKey("key", "Fixture", 1) to bytes
            }
        val context = RuntimeEnvironment.getApplication()
        val job = async {
            runCatching {
                recall.apply(
                    context,
                    context.getSharedPreferences("r", 0),
                    channel.copy(decoder = "DMR", dmrKeyRef = "key"),
                    host,
                )
            }
        }
        entered.await()
        recall.cancel()
        release.complete(Unit)
        assertTrue(job.await().isFailure)
        assertTrue(host.effects.isEmpty())
        assertTrue(bytes.all { it == 0.toByte() })
    }

    @Test
    fun manualCapabilityRejectionHappensBeforeChangingDecoderOrReceiver() = runBlocking {
        val radio = RadioController()
        radio.mutable.value =
            radio.state.value.copy(
                running = true,
                sourceCapabilities = BuiltInRtlSource.CAPABILITIES,
            )
        val host = Host(radio)
        val context = RuntimeEnvironment.getApplication()
        val unsupported = channel.copy(sampleRate = 2000000)
        assertTrue(
            runCatching {
                    ChannelRecall(radio, DecoderSelection(emptyMap()))
                        .apply(context, context.getSharedPreferences("r", 0), unsupported, host)
                }
                .isFailure
        )
        assertTrue(host.effects.isEmpty())
    }

    @Test
    fun pendingRecallDoesNotOverwriteANewerUnsettledRadioCommand() = runBlocking {
        val radio = RadioController()
        val host = Host(radio)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val bytes = ByteArray(32) { 3 }
        val recall =
            ChannelRecall(radio, DecoderSelection(emptyMap())) { _, _ ->
                entered.complete(Unit)
                release.await()
                DmrSavedKey("key", "Fixture", 1) to bytes
            }
        val context = RuntimeEnvironment.getApplication()
        val request = async {
            runCatching {
                recall.apply(
                    context,
                    context.getSharedPreferences("r", 0),
                    channel.copy(decoder = "DMR", dmrKeyRef = "key"),
                    host,
                )
            }
        }
        entered.await()
        radio.cancelChannelWork("A new tune is queued but has not updated RadioState yet")
        release.complete(Unit)
        assertTrue(request.await().isFailure)
        assertTrue(host.effects.isEmpty())
        assertTrue(bytes.all { it == 0.toByte() })
    }

    @Test
    fun scanAuthorizationDoesNotUnlockUserControlsAndLockDoesNotCancelScan() {
        val radio = RadioController()
        var cancellations = 0
        radio.cancelChannelActions = { cancellations++ }
        radio.lockTuning(true)
        assertEquals(0, cancellations)
        assertFalse(radio.userCommands.allows())
        radio.channelAction.set(true)
        try {
            assertTrue(radio.userCommands.allows())
            radio.setReceiver(ReceiverSettings(DemodMode.NFM))
        } finally {
            radio.channelAction.set(false)
        }
        assertTrue(radio.state.value.tuningLocked)
        assertFalse(radio.userCommands.allows())
        assertEquals(0, cancellations)
    }
}
