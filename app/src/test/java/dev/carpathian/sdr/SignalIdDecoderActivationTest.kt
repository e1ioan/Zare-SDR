package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.signalid.*
import org.junit.Assert.*
import org.junit.Test

class SignalIdDecoderActivationTest {
    private val rate = 2_048_000
    private val caps =
        Capabilities("Live test source", sampleRates = setOf(rate, 1_024_000), canRetune = true)

    private fun live(center: Long, settings: ReceiverSettings = ReceiverSettings.DEFAULT) =
        RadioState(
            sourceId = 41,
            config = RadioConfig(center, rate),
            sourceCapabilities = caps,
            running = true,
            pooledIq = true,
            receiver = settings,
        )

    private fun plan(
        st: RadioState,
        id: String,
        name: String,
        target: Long,
        proofHz: Long = target,
        reason: String? = null,
    ): SignalIdDecoderChange {
        val proof = SignalProof(id, name, Strength.CONFIRMED, "test evidence", 1, 0, 1, proofHz)
        val features = SignalFeatureMeter(0.0, 7500.0).finish().copy(occupiedHz = 6500.0)
        val card =
            SignalCard(
                ProbePlan(
                    st.config.sampleRate,
                    st.config.frequencyHz,
                    target,
                    st.usableBandwidthHz,
                    15100,
                ),
                0,
                1,
                1,
                1,
                0,
                0,
                0,
                features,
                listOf(proof),
                false,
            )
        return signalIdDecoderChange(
            IdentifyView(1, target, st.sourceId, 0, 0, "", card),
            proof,
            st,
            activationReason = reason,
        )
    }

    @Test
    fun allImplementedSignalProofsHaveAnEligibleDecoderAction() {
        data class Case(
            val id: String,
            val name: String,
            val center: Long,
            val target: Long,
            val rf: Long = target,
        )
        val cases =
            listOf(
                Case("RDS", "FM broadcast RDS", 99_800_000, 100_100_000),
                Case("ADSB", "ADS-B", 1_089_900_000, 1_090_001_000, 1_090_000_000),
                Case("ACARS", "ACARS", 131_600_000, 131_725_000),
                Case("AIS", "AIS A", 162_000_000, 161_976_100, 161_975_000),
                Case("APRS", "APRS", 144_500_000, 144_800_000),
                Case("SSTV", "SSTV · Robot36", 145_500_000, 145_600_000),
                Case("RS41", "RS41", 403_000_000, 403_250_000),
                Case("ISM", "Auriol/Vauno-TH", 433_600_000, 433_915_779),
                Case("DMR", "DMR", 446_000_000, 446_100_000),
                Case("M17", "M17", 433_000_000, 433_450_000),
                Case("YSF", "Yaesu System Fusion", 438_000_000, 438_100_000),
                Case("DSTAR", "D-STAR DV", 438_000_000, 438_100_000),
                Case("BALLOON", "Wenet Classic", 441_000_000, 441_200_000),
                Case("BALLOON", "Wenet v2", 441_000_000, 441_200_000),
                Case("BALLOON", "Horus Binary v2", 434_000_000, 434_250_000),
            )
        assertEquals(decoderOrder.toSet(), cases.map { it.id }.toSet())
        for (case in cases) {
            val st = live(case.center, ReceiverSettings(DemodMode.USB, amBandwidthHz = 6000))
            val action = plan(st, case.id, case.name, case.target, case.rf)
            assertNull(case.id + ": " + action.reason, action.reason)
            assertEquals(case.rf, action.frequencyHz)
            assertEquals(action.centerHz + action.offset, action.frequencyHz)
            assertTrue(
                decoderSupports(
                    case.id,
                    st.decoderTuningAt(
                        action.frequencyHz,
                        action.centerHz,
                        settings = action.settings,
                    ),
                    if (case.id == "ACARS") "single" else null,
                )
            )
            if (case.id == "ACARS") {
                assertEquals(DemodMode.AM, action.settings.mode)
                assertEquals(10000, action.settings.amBandwidthHz)
            }
            if (case.id in setOf("RS41", "ISM")) assertEquals(case.rf, action.centerHz)
        }
    }

    @Test
    fun rspAuriolOffsetRequiresCenterRetuneButNearbySensorDoesNot() {
        val target = 433_915_779L
        val st =
            live(433_600_000)
                .copy(
                    rsp = true,
                    config = RadioConfig(433_600_000, 2_000_000),
                    iqFormat = SampleFormat.CS16_LE,
                    sourceCapabilities = RspSource.RSP1B_CAPABILITIES,
                )
        val action = plan(st, "ISM", "Auriol/Vauno-TH", target)
        assertNull(action.reason)
        assertEquals(target, action.centerHz)
        assertEquals(0, action.offset)
        assertTrue(action.description.contains("Retune the receiver center"))
        val near =
            st.copy(config = st.config.copy(frequencyHz = 433_920_000), channelOffsetHz = 15000)
        val nearby = plan(near, "ISM", "Auriol/Vauno-TH", target)
        assertNull(nearby.reason)
        assertEquals(433_920_000L, nearby.centerHz)
        assertEquals(433_920_000L, nearby.frequencyHz)
        assertEquals(0, nearby.offset)
        assertFalse(nearby.description.contains("Retune the receiver center"))
    }

    @Test
    fun immutableReplayRecordingLockAndUnimplementedProofsAreNotBypassed() {
        val target = 433_915_779L
        val st = live(433_600_000)
        assertTrue(
            plan(st.copy(replay = true), "ISM", "Auriol", target)
                .reason!!
                .contains("fixed RF center")
        )
        assertNull(
            plan(
                    st.copy(replay = true, config = st.config.copy(frequencyHz = 433_920_000)),
                    "ISM",
                    "Auriol",
                    target,
                )
                .reason
        )
        assertTrue(
            plan(st.copy(capturing = true), "ISM", "Auriol", target)
                .reason!!
                .contains("Finish recording")
        )
        assertTrue(
            plan(st.copy(tuningLocked = true), "ISM", "Auriol", target).reason!!.contains("locked")
        )
        assertEquals(
            "IQ source changed.",
            plan(st, "ISM", "Auriol", target, reason = "IQ source changed.").reason,
        )
        assertEquals("Not supported by Zare", plan(st, "P25", "P25 Phase 1", target).reason)
        assertNotNull(
            plan(
                    st.copy(config = RadioConfig(1_090_000_000, 1_024_000)),
                    "ADSB",
                    "ADS-B",
                    1_090_000_000,
                )
                .reason
        )
    }

    @Test
    fun decoderAtEdgeCanUseAQualifiedNewCenterButNotAReplayRetune() {
        val st = live(145_000_000)
        val target = 145_950_000L
        val action = plan(st, "DMR", "DMR", target)
        assertNull(action.reason)
        assertEquals(target, action.centerHz)
        assertNotNull(plan(st.copy(replay = true), "DMR", "DMR", target).reason)
        val fixed = st.copy(sourceCapabilities = caps.copy(canRetune = false))
        assertNotNull(plan(fixed, "DMR", "DMR", target).reason)
    }

    @Test
    fun dstarOpensInSpanAndRequiresALiveSourceToRecenter() {
        val st = live(433_000_000)
        val offset = plan(st, "DSTAR", "D-STAR DV", 433_100_000)
        assertNull(offset.reason)
        assertEquals(100000, offset.offset)
        assertEquals(DemodMode.NFM, offset.settings.mode)
        val target = 433_950_000L
        val recenter = plan(st, "DSTAR", "D-STAR DV", target)
        assertNull(recenter.reason)
        assertEquals(target, recenter.centerHz)
        assertNotNull(plan(st.copy(replay = true), "DSTAR", "D-STAR DV", target).reason)
        assertEquals(
            "IQ source changed.",
            plan(st, "DSTAR", "D-STAR DV", target, reason = "IQ source changed.").reason,
        )
    }

    @Test
    fun retuneWaitsForNewPoolGenerationNotJustDisplayedFrequency() {
        val old = live(433_600_000)
        val action = plan(old, "ISM", "Auriol", 433_915_779)
        val new =
            old.copy(
                config = old.config.copy(frequencyHz = action.centerHz),
                receiver = action.settings,
            )
        val settings = Wp1Stream.Settings(2, action.centerHz, action.settings, 0, 0, 0, 0, 1)
        fun ready(
            state: RadioState = new,
            pending: Long = 0,
            gain: Boolean = false,
            hardware: Long = action.centerHz,
            generation: Long = 2,
            pool: Wp1Stream.Settings? = settings,
            settled: Boolean = true,
        ) = signalIdRetuneReady(state, action, pending, gain, hardware, generation, pool, settled)
        assertTrue(ready())
        assertFalse(ready(state = old))
        assertFalse(ready(pending = action.centerHz))
        assertFalse(ready(gain = true))
        assertFalse(ready(hardware = old.config.frequencyHz))
        assertFalse(ready(generation = 3))
        assertFalse(ready(pool = null))
        assertFalse(ready(pool = settings.copy(center = old.config.frequencyHz)))
        assertFalse(ready(settled = false))
    }
}
