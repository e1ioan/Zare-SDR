package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.acars.AviationPresets
import org.junit.Assert.*
import org.junit.Test

class DecoderActionsTest {
    private class Host : DecoderActionHost {
        override var state = RadioState(config = RadioConfig(145500000, 1024000, 14))
        override var wavActive = false
        override var recordingOnly = false
        override var busy = false
        var offeredCenter: Long? = null
        var offeredRate: Int? = null
        var switchRate: (() -> Unit)? = null

        override fun pendingDecoder(protocol: String, tuning: DecoderTuning, reason: String) {
            require(reason.isNotBlank())
            events.add("pending:$protocol")
        }

        override fun offerRate(message: String, rate: Int?, centerHz: Long, apply: () -> Unit) {
            offeredCenter = centerHz
            offeredRate = rate
            switchRate = if (rate != null) apply else null
            error(message)
        }

        val events = mutableListOf<String>()
        var prepared: StationPreset? = null
        var launched: RadioConfig? = null
        var activation: DecoderTuning? = null
        var digitalOffset: Int? = null
        var requestedTune: Pair<Long, Boolean>? = null

        override fun currentPreset() =
            StationPreset(
                "test",
                "Test",
                state.config.copy(frequencyHz = state.config.frequencyHz + state.channelOffsetHz),
                state.receiver,
                zoom = 4f,
            )

        override fun remember() {
            events.add("checkpoint")
        }

        override fun markRestore(p: StationPreset) {
            events.add("mark")
        }

        override fun prepare(p: StationPreset, clearChannel: Boolean, clearPending: Boolean) {
            prepared = p
            events.add("prepare:$clearChannel:$clearPending")
        }

        override fun restore(current: RadioState, p: StationPreset, reason: String) {
            events.add("restore")
            ReceiverPresetActions(
                    tune = { hz, force ->
                        requestedTune = hz to force
                        events.add("tune")
                    },
                    applyView = ::applyView,
                    pending = ::pending,
                    stop = ::stop,
                    launch = ::launch,
                )
                .restore(current, p, reason)
        }

        override fun chooseAcars(id: String) {
            events.add("plan:$id")
        }

        override fun stop(reason: String) {
            events.add("stop")
        }

        override fun applyView(p: StationPreset) {
            events.add("view")
        }

        override fun pending(p: StationPreset) {
            events.add("pending")
        }

        override fun tuneAcarsChannel(offsetHz: Int) {
            digitalOffset = offsetHz
            events.add("digital")
        }

        override fun launch(config: RadioConfig) {
            launched = config
            events.add("launch")
        }

        override fun rememberSonde(hz: Long) {
            events.add("sonde:$hz")
        }

        override fun select(protocol: String, enabled: Boolean, tuning: DecoderTuning?) {
            activation = tuning
            events.add("select:$protocol:$enabled")
        }

        override fun pcmStarted() {
            events.add("pcm")
        }

        override fun showSstv() {
            events.add("window")
        }

        override fun error(message: String) {
            events.add("error")
        }
    }

    @Test
    fun recordingPanelCannotStartLiveUsbWhileOpeningOrAfterEof() {
        val h = Host()
        h.recordingOnly = true
        val actions = DecoderActions(h)
        for (justFinished in listOf(false, true)) {
            h.state = h.state.copy(running = false, replay = justFinished)
            actions.start("DMR")
            actions.startAcars("single:131725000")
            assertNull(h.launched)
        }
        assertEquals(listOf("error", "error", "error", "error"), h.events)
        h.recordingOnly = false
        actions.start("DMR")
        assertNotNull(h.launched)
    }

    @Test
    fun lockedDecoderCommandsDoNotChangeWavOrLiveSelection() {
        for (wav in listOf(false, true)) {
            val h = Host()
            h.state = h.state.copy(tuningLocked = true)
            h.wavActive = wav
            val actions = DecoderActions(h)
            actions.start("APRS")
            actions.start("APRS", enabled = false)
            actions.startAcars("single:131725000")
            assertEquals(listOf("error", "error", "error"), h.events)
            assertNull(h.prepared)
            assertNull(h.activation)
        }
    }

    @Test
    fun aprsEnableKeepsCurrentFrequencyAndExplicitTuneUsesSelection() {
        val h = Host()
        h.state =
            RadioState(
                running = true,
                config = RadioConfig(144_390_000, 1_024_000, 14),
                receiver = ReceiverSettings(DemodMode.NFM),
            )
        val actions = DecoderActions(h)
        actions.start("APRS")
        assertEquals(144_390_000L, h.prepared?.radio?.frequencyHz)
        assertEquals(144_390_000L, h.activation?.frequencyHz)
        actions.start("APRS", 144_800_000)
        assertEquals(144_800_000L, h.prepared?.radio?.frequencyHz)
        assertEquals(144_800_000L, h.activation?.frequencyHz)
    }

    @Test
    fun pooledRspProfilesUseNativeRateAndRdsKeepsReceiverProfile() {
        val h = Host()
        h.state =
            RadioState(
                rsp = true,
                pooledIq = true,
                running = true,
                iqFormat = SampleFormat.CS16_LE,
                config = RadioConfig(100_000_000, 2_000_000),
                sourceCapabilities = RspSource.CAPABILITIES,
            )
        val actions = DecoderActions(h)
        actions.start("RDS")
        assertEquals(listOf("checkpoint", "select:RDS:true"), h.events)
        assertEquals(h.state.decoderTuning(), h.activation)
        for ((id, hz) in
            listOf(
                "AIS" to 162_000_000L,
                "RS41" to 403_275_000L,
                "ISM" to 433_920_000L,
                "ISM" to 868_300_000L,
            )) {
            h.events.clear()
            actions.start(id, hz)
            assertEquals("select:$id:true", h.events.last())
            assertEquals(hz, h.activation?.frequencyHz)
            assertEquals(2_000_000, h.activation?.sampleRate)
            assertEquals(SampleFormat.CS16_LE, h.activation?.format)
        }
        h.events.clear()
        actions.start("ADSB")
        assertEquals("select:ADSB:true", h.events.last())
        assertEquals(2_000_000, h.activation?.sampleRate)
        assertEquals(SampleFormat.CS16_LE, h.activation?.format)
    }

    @Test
    fun enablingDmrOnAnInSpanRspChannelKeepsTheHardwareCenter() {
        val h = Host()
        h.state =
            RadioState(
                rsp = true,
                pooledIq = true,
                running = true,
                iqFormat = SampleFormat.CS16_LE,
                config = RadioConfig(438_375_000, 2_000_000),
                channelOffsetHz = 100_000,
                sourceCapabilities = RspSource.CAPABILITIES,
            )
        DecoderActions(h).start("DMR")
        assertEquals(
            listOf("checkpoint", "mark", "prepare:true:true", "view", "select:DMR:true"),
            h.events,
        )
        val tuned = checkNotNull(h.activation)
        assertEquals(438_475_000L, tuned.frequencyHz)
        assertEquals(438_375_000L, tuned.centerHz)
        assertEquals(2_000_000, tuned.sampleRate)
        assertEquals(DemodMode.NFM, tuned.mode)
        assertEquals(SampleFormat.CS16_LE, tuned.format)
    }

    @Test
    fun stoppingOnlyCheckpointsAndDisablesSelection() {
        val h = Host()
        DecoderActions(h).start("AIS", enabled = false)
        assertEquals(listOf("checkpoint", "select:AIS:false"), h.events)
    }

    @Test
    fun wavStartsSupportedPcmDecodersWithoutRadioActions() {
        listOf("APRS", "SSTV", "ACARS").forEach { id ->
            val h = Host()
            h.wavActive = true
            h.busy = true
            DecoderActions(h).start(id)
            assertEquals(
                listOf("select:$id:true", "pcm") +
                    if (id == "SSTV") listOf("window") else emptyList<String>(),
                h.events,
            )
            assertNull(h.prepared)
        }
        val h = Host()
        h.wavActive = true
        DecoderActions(h).start("AIS")
        assertEquals(listOf("pending:AIS", "error"), h.events)
    }

    @Test
    fun compatibleReplayActivatesWithoutChangingRecordedProfile() {
        val h = Host()
        h.state =
            h.state.copy(
                running = true,
                replay = true,
                config = RadioConfig(1090000000, 2048000, 14),
            )
        DecoderActions(h).start("ADSB", preferCurrentInput = true)
        assertEquals(listOf("checkpoint", "select:ADSB:true"), h.events)
        assertEquals(1090000000L, h.activation!!.frequencyHz)
        assertNull(h.prepared)
        val bad = Host()
        bad.state = bad.state.copy(running = true, replay = true, config = RadioConfig(100_000_000, 2_048_000))
        DecoderActions(bad).start("ADSB", preferCurrentInput = true)
        assertEquals(listOf("pending:ADSB", "error"), bad.events)
    }

    @Test
    fun blockedLiveRequestsDoNotSaveOrReconfigure() {
        val h = Host()
        h.busy = true
        DecoderActions(h).start("ADSB", preferCurrentInput = true)
        assertEquals(listOf("error"), h.events)
        val recording = Host()
        recording.state = recording.state.copy(audioRecording = true)
        DecoderActions(recording).start("AIS")
        assertEquals(listOf("error"), recording.events)
    }

    @Test
    fun wideAdsbAttachesDuringIqCaptureAndPreservesExplicitStartRate() {
        val h = Host()
        val wide = RadioConfig(1_090_000_000, 5_120_000)
        val caps = RspSource.capabilitiesFor(isRsp1b = true, wideFieldTest = true)
        h.state =
            RadioState(
                running = true,
                capturing = true,
                sourceId = 77,
                rsp = true,
                iqFormat = SampleFormat.CS16_LE,
                pooledIq = true,
                config = wide,
                sourceCapabilities = caps,
            )
        DecoderActions(h).start("ADSB", preferCurrentInput = true)
        assertEquals(listOf("checkpoint", "select:ADSB:true"), h.events)
        assertEquals(h.state.decoderTuning(), h.activation)
        assertNull(h.launched)
        h.events.clear()
        h.state = h.state.copy(config = wide.copy(frequencyHz = 1_089_900_000), channelOffsetHz = 1000)
        DecoderActions(h).start("ADSB", preferCurrentInput = true)
        assertEquals(listOf("checkpoint", "select:ADSB:true"), h.events)
        assertEquals(1_089_900_000L, h.activation!!.centerHz)
        h.events.clear()
        h.state = h.state.copy(config = wide.copy(frequencyHz = 100_000_000))
        DecoderActions(h).start("ADSB", preferCurrentInput = true)
        assertEquals(listOf("error"), h.events)
        h.events.clear()
        h.state = RadioState(config = wide.copy(frequencyHz = 100_000_000))
        DecoderActions(h).start("ADSB", preferCurrentInput = true)
        assertEquals(wide, receiverStartConfig(caps, h.launched!!, 2_000_000))
        assertEquals(5_120_000, h.activation!!.sampleRate)
    }

    @Test
    fun adsbSwitchCentersLiveReceiversEvenIfTheVfoIsAlreadyAt1090NearTheEdge() {
        val target = 1_090_000_000L
        val sources = listOf(
            BuiltInRtlSource.CAPABILITIES to 2_048_000,
            RspSource.CAPABILITIES to 2_000_000,
            RspSource.capabilitiesFor(isRsp1b = true, wideFieldTest = true) to 5_120_000,
        )
        for ((caps, rate) in sources) {
            val edgeOffset = caps.modeFor(RadioConfig(target, rate))!!.usableBandwidthHz / 2 - 150_000
            for ((center, offset) in listOf(100_000_000L to 0, (target - edgeOffset) to edgeOffset)) {
                val h = Host()
                h.state = RadioState(
                    running = true,
                    config = RadioConfig(center, rate),
                    channelOffsetHz = offset,
                    sourceCapabilities = caps,
                    iqFormat = caps.sampleFormat,
                    pooledIq = true,
                )
                DecoderActions(h).start("ADSB", preferCurrentInput = true)
                assertEquals("select:ADSB:true", h.events.last())
                assertEquals(target to true, h.requestedTune)
                assertNull(h.launched)
                assertEquals(target, h.activation!!.centerHz)
                assertEquals(rate, h.activation!!.sampleRate)
            }
        }
    }

    @Test
    fun aisSwitchTunesBothChannelsOnRtlAndRspFromStoppedLiveAndOffsetInputs() {
        val target = 162_000_000L
        for ((caps, rate) in listOf(
            BuiltInRtlSource.CAPABILITIES to 1_024_000,
            RspSource.CAPABILITIES to 2_000_000,
            RspSource.capabilitiesFor(isRsp1b = true, wideFieldTest = true) to 5_120_000,
        )) {
            for ((running, center, offset) in listOf(
                Triple(false, 100_000_000L, 0),
                Triple(true, 100_000_000L, 0),
                Triple(true, target - 100_000, 100_000),
            )) {
                val h = Host()
                h.state = RadioState(
                    running = running,
                    config = RadioConfig(center, rate),
                    channelOffsetHz = offset,
                    sourceCapabilities = caps,
                    iqFormat = caps.sampleFormat,
                )
                DecoderActions(h).start("AIS", preferCurrentInput = true)
                assertTrue("AIS at ${caps.name}, running=$running, center=$center: ${h.events}",
                    "select:AIS:true" in h.events)
                assertEquals(target, h.activation!!.centerHz)
                assertEquals(target, h.activation!!.frequencyHz)
                assertEquals(rate, h.activation!!.sampleRate)
                if (running) {
                    assertEquals(target to true, h.requestedTune)
                    assertNull(h.launched)
                } else assertEquals(RadioConfig(target, rate), h.launched)
            }
        }
    }

    @Test
    fun narrowAisInputOffersAnEligibleRateAtTheMarineCenterBeforeRetuning() {
        val h = Host()
        h.state = RadioState(
            running = true,
            config = RadioConfig(100_000_000, 250_000),
            sourceCapabilities = BuiltInRtlSource.CAPABILITIES,
        )
        DecoderActions(h).start("AIS", preferCurrentInput = true)
        assertEquals(listOf("pending:AIS", "error"), h.events)
        assertEquals(162_000_000L, h.offeredCenter)
        assertEquals(1_024_000, h.offeredRate)
        checkNotNull(h.switchRate).invoke()
        assertEquals(RadioConfig(162_000_000, 1_024_000), h.launched)
        assertEquals(162_000_000L, h.activation!!.centerHz)
    }

    @Test
    fun decoderSwitchAppliesRequiredModeAndKeepsTheListeningFrequency() {
        for ((id, freq, mode) in listOf(
            Triple("APRS", 144_390_000L, DemodMode.NFM),
            Triple("DMR", 438_475_000L, DemodMode.NFM),
            Triple("RDS", 92_500_000L, DemodMode.WFM),
        )) {
            val h = Host()
            h.state = RadioState(
                running = true,
                config = RadioConfig(freq - 100_000, 2_048_000),
                channelOffsetHz = 100_000,
                receiver = ReceiverSettings(DemodMode.AM),
                sourceCapabilities = BuiltInRtlSource.CAPABILITIES,
            )
            DecoderActions(h).start(id, preferCurrentInput = true)
            assertEquals("select:$id:true", h.events.last())
            assertEquals(freq, h.activation!!.frequencyHz)
            assertEquals(freq - 100_000, h.activation!!.centerHz)
            assertEquals(mode, h.activation!!.mode)
            assertNull(h.requestedTune)
            assertNull(h.launched)
        }
    }

    @Test
    fun decoderSwitchUsesSensorProfileAndRespectsExplicitFrequencyAndFixedIq() {
        val h = Host()
        h.state = RadioState(running = true, config = RadioConfig(100_000_000, 2_048_000))
        DecoderActions(h).start("ISM", preferCurrentInput = true)
        assertEquals(433_920_000L, h.activation!!.centerHz)
        h.events.clear()
        h.state = h.state.copy(config = RadioConfig(403_000_000, 2_048_000))
        DecoderActions(h).start("RS41", 403_500_000)
        assertEquals(403_500_000L, h.activation!!.centerHz)
        for (id in listOf("SSTV", "BALLOON")) {
            h.events.clear()
            DecoderActions(h).start(id, preferCurrentInput = true)
            assertEquals(h.state.decoderTuning(), h.activation)
            assertFalse("restore" in h.events)
        }
        h.state = h.state.copy(replay = true)
        h.events.clear()
        DecoderActions(h).start("AIS", preferCurrentInput = true)
        assertEquals(listOf("pending:AIS", "error"), h.events)
    }

    @Test
    fun stoppedDecoderStartPreparesThenLaunchesUsb() {
        val h = Host()
        h.state = h.state.copy(sourceCapabilities = BuiltInRtlSource.CAPABILITIES)
        DecoderActions(h).start("ADSB", preferCurrentInput = true)
        assertNull(h.launched)
        assertEquals(listOf("pending:ADSB", "error"), h.events)
        assertEquals(1_090_000_000L, h.offeredCenter)
        assertEquals(2048000, h.offeredRate)
        h.events.clear()
        checkNotNull(h.switchRate).invoke()
        assertEquals(
            listOf(
                "checkpoint",
                "mark",
                "prepare:true:true",
                "restore",
                "view",
                "pending",
                "select:ADSB:true",
                "launch",
            ),
            h.events,
        )
        assertEquals(1090000000L, h.prepared!!.radio.frequencyHz)
        assertEquals(2048000, h.prepared!!.radio.sampleRate)
        assertEquals(h.prepared!!.radio, h.launched)
    }

    @Test
    fun liveSondeRetunesAtTheSameRateThenActivates() {
        val h = Host()
        h.state = h.state.copy(running = true)
        DecoderActions(h).start("RS41", 403500000)
        assertEquals(
            listOf(
                "checkpoint",
                "mark",
                "prepare:true:true",
                "restore",
                "tune",
                "view",
                "sonde:403500000",
                "select:RS41:true",
            ),
            h.events,
        )
        assertEquals(403500000L, h.prepared!!.radio.frequencyHz)
        assertNull(h.launched)
    }

    @Test
    fun invalidProfileDoesNotMutateReceiver() {
        val h = Host()
        DecoderActions(h).start("RDS")
        assertEquals(listOf("error"), h.events)
        assertNull(h.prepared)
    }

    @Test
    fun regionalAcarsRetainsPlanCenterAndPrimaryListeningFrequency() {
        val plan = AviationPresets.acars.first()
        val h = Host()
        h.state = h.state.copy(running = true)
        DecoderActions(h).startAcars(plan.id)
        assertEquals(
            listOf(
                "checkpoint",
                "mark",
                "stop",
                "plan:${plan.id}",
                "prepare:true:false",
                "view",
                "pending",
                "select:ACARS:true",
                "launch",
            ),
            h.events,
        )
        assertEquals(plan.centerHz, h.launched!!.frequencyHz)
        assertEquals(plan.channelsHz.first(), h.prepared!!.radio.frequencyHz)
        assertEquals(plan.centerHz, h.activation!!.centerHz)
        assertEquals(plan.channelsHz.first(), h.activation!!.frequencyHz)
    }

    @Test
    fun regionalAcarsAttachesToAnAlreadyMatchingLiveCapture() {
        val plan = AviationPresets.EUROPE_ACARS
        val h = Host()
        h.state =
            h.state.copy(
                running = true,
                config = RadioConfig(plan.centerHz, plan.sampleRate, 14),
                receiver = ReceiverSettings(DemodMode.AM),
            )
        DecoderActions(h).startAcars(plan.id)
        assertEquals(
            listOf(
                "checkpoint",
                "mark",
                "plan:${plan.id}",
                "prepare:true:true",
                "digital",
                "view",
                "select:ACARS:true",
            ),
            h.events,
        )
        assertEquals(100_000, h.digitalOffset)
        assertEquals(plan.centerHz, h.activation!!.centerHz)
        assertEquals(plan.channelsHz.first(), h.activation!!.frequencyHz)
        assertNull(h.launched)
    }

    @Test
    fun regionalAcarsReplayChecksSpanBeforeSelectingPlan() {
        val plan = AviationPresets.acars.first()
        val h = Host()
        h.state =
            h.state.copy(
                running = true,
                replay = true,
                config = RadioConfig(plan.centerHz, plan.sampleRate, 14),
                receiver = ReceiverSettings(DemodMode.AM),
            )
        DecoderActions(h).startAcars(plan.id)
        assertEquals(listOf("checkpoint", "plan:${plan.id}", "select:ACARS:true"), h.events)
        val bad = Host()
        bad.state = bad.state.copy(running = true, replay = true)
        DecoderActions(bad).startAcars(plan.id)
        assertEquals(listOf("plan:${plan.id}", "pending:ACARS", "error"), bad.events)
    }

    @Test
    fun regionalAcarsNativeReplayUsesPooledInputContract() {
        val plan = AviationPresets.EUROPE_ACARS
        val h = Host()
        h.state =
            h.state.copy(
                running = true,
                replay = true,
                pooledIq = true,
                iqFormat = SampleFormat.CS16_LE,
                config = RadioConfig(plan.centerHz, 2_000_000),
                receiver = ReceiverSettings(DemodMode.AM),
            )
        val valid = h.state
        DecoderActions(h).startAcars(plan.id)
        assertEquals(listOf("checkpoint", "plan:${plan.id}", "select:ACARS:true"), h.events)
        assertEquals(valid.decoderTuning(), h.activation)
        for (unsupported in
            listOf(
                valid.copy(pooledIq = false),
                valid.copy(iqFormat = SampleFormat.CF32_LE),
                valid.copy(config = valid.config.copy(sampleRate = 4_000_000)),
                valid.copy(config = valid.config.copy(frequencyHz = 130_000_000)),
            )) {
            h.state = unsupported
            h.events.clear()
            DecoderActions(h).startAcars(plan.id)
            val expected =
                if (unsupported.config.frequencyHz == plan.centerHz)
                    listOf("checkpoint", "plan:${plan.id}", "select:ACARS:true")
                else listOf("plan:${plan.id}", "pending:ACARS", "error")
            assertEquals(expected, h.events)
        }
    }

    @Test
    fun mainAcarsPresetSelectsWideHardwareRateAndPooledReplay() {
        val preset = AviationPresets.NORTH_AMERICA_ACARS
        val h = Host()
        h.state =
            h.state.copy(
                running = true,
                rsp = true,
                pooledIq = true,
                iqFormat = SampleFormat.CS16_LE,
                config = RadioConfig(preset.centerHz, 2_000_000),
                sourceCapabilities = RspSource.CAPABILITIES,
                receiver = ReceiverSettings(DemodMode.AM),
            )
        DecoderActions(h).startAcars(preset.id)
        assertNull(h.launched)
        assertEquals(5_120_000, h.offeredRate)
        checkNotNull(h.switchRate).invoke()
        assertEquals(RadioConfig(preset.centerHz, 5_120_000), h.launched)
        assertEquals(5_120_000, h.activation!!.sampleRate)
        assertTrue(h.activation!!.pooledIq)
        assertEquals(5_000_000, h.activation!!.usableBandwidthHz)
        assertEquals(preset.channelsHz.first(), h.prepared!!.radio.frequencyHz)

        h.state = h.state.copy(replay = true, config = RadioConfig(preset.centerHz, 5_120_000))
        h.events.clear()
        DecoderActions(h).startAcars(preset.id)
        assertEquals(listOf("checkpoint", "plan:${preset.id}", "select:ACARS:true"), h.events)
        assertEquals(h.state.decoderTuning(), h.activation)
    }

    @Test
    fun rsp1bMainAcarsPresetSelectsSameWideNativePathAsRsp1a() {
        val preset = AviationPresets.NORTH_AMERICA_ACARS
        val h = Host()
        h.state =
            h.state.copy(
                running = true,
                rsp = true,
                pooledIq = true,
                iqFormat = SampleFormat.CS16_LE,
                config = RadioConfig(preset.centerHz, 2_000_000),
                sourceCapabilities = RspSource.RSP1B_CAPABILITIES,
                receiver = ReceiverSettings(DemodMode.AM),
            )
        DecoderActions(h).startAcars(preset.id)
        assertNull(h.launched)
        assertEquals(5_120_000, h.offeredRate)
        checkNotNull(h.switchRate).invoke()
        assertEquals(RadioConfig(preset.centerHz, 5_120_000), h.launched)
        assertEquals(5_120_000, h.activation!!.sampleRate)
        assertTrue(h.activation!!.pooledIq)
        assertEquals(5_000_000, h.activation!!.usableBandwidthHz)
        assertEquals(preset.channelsHz.first(), h.prepared!!.radio.frequencyHz)
    }

    @Test
    fun mainAcarsPresetRejectsInsufficientHardwareFilterBeforeMutatingState() {
        val preset = AviationPresets.NORTH_AMERICA_ACARS
        for (rate in listOf(2_000_000, 5_120_000)) {
            val h = Host()
            h.state =
                h.state.copy(
                    running = true,
                    rsp = true,
                    pooledIq = true,
                    iqFormat = SampleFormat.CS16_LE,
                    config = RadioConfig(preset.centerHz, rate),
                    sourceCapabilities =
                        Capabilities(
                            "Narrow filter fixture",
                            SampleFormat.CS16_LE,
                            setOf(rate),
                            frequencyRangeHz = 118_000_000L..137_000_000L,
                            modeOverrides =
                                listOf(
                                    QualifiedMode(
                                        "narrow",
                                        118_000_000L..137_000_000L,
                                        rate,
                                        tunerFilterBandwidthHz = 1_536_000,
                                    )
                                ),
                        ),
                )
            DecoderActions(h).startAcars(preset.id)
            assertEquals(listOf("plan:${preset.id}", "pending:ACARS", "error"), h.events)
            assertNull(h.launched)
            h.state = h.state.copy(replay = true)
            h.events.clear()
            DecoderActions(h).startAcars(preset.id)
            assertEquals(listOf("plan:${preset.id}", "pending:ACARS", "error"), h.events)
        }
    }

    @Test
    fun regionalAcarsStoppedLaunchesButWavKeepsPlayback() {
        val plan = AviationPresets.acars.first()
        val stopped = Host()
        DecoderActions(stopped).startAcars(plan.id)
        assertTrue(stopped.events.contains("launch"))
        assertEquals(plan.centerHz, stopped.launched?.frequencyHz)
        assertFalse(stopped.events.contains("stop"))
        val wav = Host()
        wav.wavActive = true
        DecoderActions(wav).startAcars(plan.id)
        assertEquals(listOf("select:ACARS:true", "pcm"), wav.events)
    }
}
