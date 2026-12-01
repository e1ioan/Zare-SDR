package dev.carpathian.sdr

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.rsp.NativeRsp
import dev.carpathian.sdr.rsp.UsbIdentity
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Model-specific RSP profiles. Never infer authenticity from USB IDs. The service acquisition
 * thread owns native open/read/DSP/tune/close and the Android FD. Cross-thread close only cancels;
 * acquisitionIdle remains false through all cleanup.
 */
internal class RspSource(
    context: Context,
    private val device: UsbDevice,
    startupGains: Gains? = null,
) : SdrSource, MeasuredUsbSource {
    private val app = context.applicationContext

    private enum class Board(
        val pid: Int,
        val profile: Int,
        val prefix: String,
        val midStart: Long,
    ) {
        RSP1A(0x3000, 1, "rsp", 60_000_000L),
        RSP1B(0x3050, 2, "rsp1b", 50_000_000L),
    }

    private val board =
        requireNotNull(
            Board.entries.find { device.vendorId == 0x1df7 && it.pid == device.productId }
        ) {
            "Unsupported RSP USB identity"
        }
    private val nativeProfile = board.profile
    @Volatile
    override var capabilities = if (board == Board.RSP1B) RSP1B_CAPABILITIES else CAPABILITIES
        private set

    override fun freshSource(): SdrSource = RspSource(app, device)

    data class Gains(
        val lnaState: Int = 3,
        val ifReductionDb: Int = 50,
        val autoIf: Boolean = false,
    )

    companion object {
        const val HARDWARE_RATE = 2_000_000
        const val WIDE_HARDWARE_RATE = 5_120_000
        const val LNA_CONTROL = "rsp.lna"
        const val IF_REDUCTION_CONTROL = "rsp.ifgr"
        const val AUTO_IF_CONTROL = "rsp.autoif"
        const val BIAS_T_CONTROL = "rsp.biast"
        const val ADC_RESOLUTION = "source.adcResolution"

        private val defaultGains = Gains()

        private fun mode(id: String, band: GainBand, rate: AcquisitionRate) =
            QualifiedMode(
                id,
                band.range,
                rate.samplesPerSecond,
                fixedControls =
                    listOf(
                        DeviceControl.Fixed(BIAS_T_CONTROL, "Bias-T", "Off"),
                        DeviceControl.Fixed(ADC_RESOLUTION, "IQ resolution", "${rate.deliveredBits}-bit"),
                    ),
                integerControls =
                    listOf(
                        DeviceControl.IntegerDeviceControl(
                            LNA_CONTROL,
                            "LNA state",
                            0..band.maxLna,
                            defaultGains.lnaState,
                            "state",
                            gainEffect = GainEffect.REDUCES,
                        ),
                        DeviceControl.IntegerDeviceControl(
                            IF_REDUCTION_CONTROL,
                            "IF gain reduction",
                            20..59,
                            defaultGains.ifReductionDb,
                            "dB",
                            description = "Manual value; starting reduction when Auto IF is on.",
                            gainEffect = GainEffect.REDUCES,
                        ),
                        DeviceControl.IntegerDeviceControl(
                            AUTO_IF_CONTROL,
                            "Auto IF gain",
                            0..1,
                            0,
                            "",
                            toggle = true,
                            description = "Adjusts IF reduction automatically; LNA remains manual.",
                            gainEffect = GainEffect.AUTOMATIC,
                        ),
                    ),
                tunerFilterBandwidthHz = rate.filterHz,
            )

        private val centers = 1_000L..2_000_000_000L

        private data class AcquisitionRate(
            val id: String,
            val samplesPerSecond: Int,
            val filterHz: Int,
            val deliveredBits: Int,
        )

        // Discovery defaults for selecting the first clock. The firmware session supplies
        // the run-time table from native/rsp/acquisition_modes.h before Ready.
        private val acquisitionRates =
            listOf(
                AcquisitionRate("2m", HARDWARE_RATE, 1_536_000, 14),
                AcquisitionRate("2m048", 2_048_000, 1_536_000, 12),
                AcquisitionRate("5m12", WIDE_HARDWARE_RATE, 5_000_000, 14),
                AcquisitionRate("6m144", 6_144_000, 6_000_000, 12),
                AcquisitionRate("8m192", 8_192_000, 7_000_000, 10),
            )

        private data class GainBand(val id: String, val range: LongRange, val maxLna: Int)

        private fun capabilities(board: Board, rates: List<AcquisitionRate>): Capabilities {
            val bands =
                listOf(
                    GainBand("low", centers.first until board.midStart, 6),
                    GainBand("mid", board.midStart until 1_000_000_000L, 9),
                    GainBand("high", 1_000_000_000L..centers.last, 8),
                )
            val modes =
                rates.flatMap { rate ->
                    bands.map { band -> mode("${board.prefix}.${rate.id}.${band.id}", band, rate) }
                }
            return Capabilities(
                name = board.name,
                ratePreferenceId = "Experimental ${board.name}",
                sampleFormat = SampleFormat.CS16_LE,
                sampleRates = rates.map { it.samplesPerSecond }.toSet(),
                frequencyRangeHz = centers,
                canRetune = true,
                maxComplexSamplesPerBlock = 4032,
                hardwareLossCounter = true,
                modeOverrides = modes,
            )
        }

        val CAPABILITIES = capabilities(Board.RSP1A, acquisitionRates)
        val RSP1B_CAPABILITIES = capabilities(Board.RSP1B, acquisitionRates)

        // ABI1 optional suffix on a Start block. Older diagnostic callers keep the 34-long prefix.
        private const val CATALOG_START = 34
        private const val RATE_FIELDS = 3
        internal val catalogMetadataSize = CATALOG_START + 2 + RATE_FIELDS * acquisitionRates.size

        internal fun openedCapabilities(profile: Int, metadata: LongArray): Capabilities {
            val board = checkNotNull(Board.entries.find { it.profile == profile })
            check(
                metadata.size >= CATALOG_START + 2 && metadata[CATALOG_START] == profile.toLong()
            ) {
                "RSP firmware session did not confirm the selected model"
            }
            val count = metadata[CATALOG_START + 1]
            check(count in 1L..((metadata.size - CATALOG_START - 2) / RATE_FIELDS).toLong()) {
                "Missing or truncated RSP acquisition rate table"
            }
            val rates =
                List(count.toInt()) { index ->
                    val at = CATALOG_START + 2 + RATE_FIELDS * index
                    val hz = metadata[at]
                    val filter = metadata[at + 1]
                    val deliveredBits = metadata[at + 2]
                    check(
                        hz in 1L..Int.MAX_VALUE && filter in 1L..Int.MAX_VALUE && deliveredBits in 1L..16L
                    ) {
                        "Invalid RSP rate, filter or ADC resolution"
                    }
                    val id =
                        acquisitionRates.find { it.samplesPerSecond.toLong() == hz }?.id
                            ?: hz.toString()
                    AcquisitionRate(id, hz.toInt(), filter.toInt(), deliveredBits.toInt())
                }
            check(rates.distinctBy { it.samplesPerSecond }.size == rates.size) {
                "Duplicate RSP acquisition rate"
            }
            return capabilities(board, rates)
        }

        // Compatibility for callers of the former field-build selector. All builds use the
        // same device declaration.
        @Suppress("UNUSED_PARAMETER")
        internal fun capabilitiesFor(isRsp1b: Boolean, wideFieldTest: Boolean): Capabilities =
            if (isRsp1b) RSP1B_CAPABILITIES else CAPABILITIES

        internal fun checkProgrammedMode(
            config: RadioConfig,
            caps: Capabilities,
            metadata: LongArray,
        ) {
            val bandwidth = checkNotNull(caps.modeFor(config)?.tunerFilterBandwidthHz)
            check(
                metadata[3] == config.sampleRate.toLong() &&
                    metadata[4] == metadata[3] &&
                    metadata[18] == config.frequencyHz &&
                    metadata[33] == bandwidth.toLong()
            ) {
                "RSP expected ${config.frequencyHz} Hz, ${config.sampleRate} S/s, filter $bandwidth Hz. " +
                    "Native reported ${metadata[18]} Hz, ${metadata[3]}/${metadata[4]} S/s, filter ${metadata[33]} Hz."
            }
        }

        internal fun clampGains(
            config: RadioConfig,
            gains: Gains,
            caps: Capabilities = CAPABILITIES,
        ): Gains {
            val mode = requireNotNull(caps.modeFor(config)) { "Unsupported RSP frequency and rate" }
            val range = mode.integerControls.first { it.id == LNA_CONTROL }.values
            return gains.copy(lnaState = gains.lnaState.coerceIn(range))
        }

        internal fun validateSettings(
            config: RadioConfig,
            gains: Gains,
            caps: Capabilities = CAPABILITIES,
        ) {
            caps.validate(config)
            val controls = checkNotNull(caps.modeFor(config)).integerControls
            val lna = controls.first { it.id == LNA_CONTROL }.values
            val ifReduction = controls.first { it.id == IF_REDUCTION_CONTROL }.values
            require(gains.lnaState in lna) {
                "LNA state must be ${lna.first}–${lna.last} at ${config.frequencyHz} Hz"
            }
            require(gains.ifReductionDb in ifReduction) {
                "IF gain reduction must be ${ifReduction.first}–${ifReduction.last} dB"
            }
        }
    }

    private data class Settings(val config: RadioConfig, val gains: Gains)

    private val gainPrefs =
        app.getSharedPreferences(
            if (board == Board.RSP1B) "rsp1bRfV1" else "rspRfV1",
            Context.MODE_PRIVATE,
        )
    private val startupGains =
        startupGains
            ?: Gains(
                gainPrefs.getInt(LNA_CONTROL, 3).coerceIn(0, 9),
                gainPrefs.getInt(IF_REDUCTION_CONTROL, 50).coerceIn(20, 59),
                gainPrefs.getInt(AUTO_IF_CONTROL, 0) == 1,
            )
    private val manager = context.applicationContext.getSystemService(UsbManager::class.java)
    private val cancelled = AtomicBoolean()
    private val used = AtomicBoolean()
    private val lock = Any()
    private var handle = 0L
    private var owner: Thread? = null
    private var applied: Settings? = null
    private val metadata = LongArray(catalogMetadataSize)
    private var readyWallNs = 0L
    private var readyCpuMs = 0L
    private var readyCounters = ""
    private var finalTiming: String? = null
    private var autoStatus: String? = null
    private var autoState = -1L
    private var autoConfirmed = -1L
    private var autoCommanded = -1L

    internal fun rfControlStatus(): String? = autoStatus

    override fun validateConfig(config: RadioConfig) =
        validateSettings(config, clampGains(config, startupGains, capabilities), capabilities)

    internal fun validateRfSettings(config: RadioConfig, gains: Gains) =
        validateSettings(config, gains, capabilities)

    internal fun programmedControls(): Map<String, Int> =
        applied
            ?.gains
            ?.let {
                mapOf(
                    LNA_CONTROL to it.lnaState,
                    IF_REDUCTION_CONTROL to it.ifReductionDb,
                    AUTO_IF_CONTROL to if (it.autoIf) 1 else 0,
                )
            }
            .orEmpty()

    private fun rememberGains(gains: Gains) {
        gainPrefs
            .edit()
            .putInt(LNA_CONTROL, gains.lnaState)
            .putInt(IF_REDUCTION_CONTROL, gains.ifReductionDb)
            .putInt(AUTO_IF_CONTROL, if (gains.autoIf) 1 else 0)
            .apply()
    }

    /** Called off the UI thread while Radio holds exclusive USB access. */
    fun loadFirmwareIfNeeded(): Boolean {
        check(UsbIdentity.same(manager, device) && manager.hasPermission(device)) {
            "RSP detached or USB permission missing"
        }
        val connection = checkNotNull(manager.openDevice(device)) { "Cannot open RSP USB device" }
        var ticket = 0L
        try {
            val raw = connection.rawDescriptors
            check(raw != null && raw.size >= 18 && raw[0] == 18.toByte() && raw[1] == 1.toByte()) {
                "RSP device descriptor unavailable"
            }
            val bcd = (raw[12].toInt() and 0xff) or ((raw[13].toInt() and 0xff) shl 8)
            if (bcd != 0x0200) return false
            // Both profiles use the native model/descriptor-gated common volatile
            // loader and the same re-enumeration / new-grant path. No EEPROM writes.
            ticket = NativeRsp.create()
            NativeRsp.uploadFirmware(ticket, connection.fileDescriptor, nativeProfile)
            return true
        } finally {
            try {
                if (ticket != 0L) NativeRsp.close(ticket, metadata)
            } finally {
                connection.close()
            }
        }
    }

    suspend fun awaitFirmwareDevice(): UsbDevice {
        // The ROM handle/grant belongs to the old USB instance. Wait until it is
        // gone and exactly one matching replacement is visible.
        return withTimeoutOrNull(8_000) {
            var replacement: UsbDevice? = null
            while (replacement == null) {
                val matches =
                    manager.deviceList.values.filter {
                        it.vendorId == device.vendorId && it.productId == device.productId
                    }
                check(matches.size <= 1) { "Connect only one matching RSP during firmware loading" }
                if (!UsbIdentity.same(manager, device)) replacement = matches.singleOrNull()
                if (replacement == null) delay(100)
            }
            replacement
        }
            ?: error(
                "RSP did not reappear after RAM firmware load. Reconnect it and press Start USB."
            )
    }

    override fun stream(config: RadioConfig, listener: SdrSource.Listener) {
        check(used.compareAndSet(false, true)) { "RSP source is single-use" }
        validateConfig(config)
        owner = Thread.currentThread()
        var ticket = 0L
        var connection: android.hardware.usb.UsbDeviceConnection? = null
        try {
            if (cancelled.get()) return
            check(UsbIdentity.same(manager, device) && manager.hasPermission(device)) {
                "RSP detached or USB permission missing"
            }
            connection = checkNotNull(manager.openDevice(device)) { "Cannot open RSP USB device" }
            ticket = NativeRsp.create()
            synchronized(lock) {
                handle = ticket
                if (cancelled.get()) NativeRsp.cancel(ticket)
            }
            if (cancelled.get()) return
            // Radio preparation already handled ROM firmware and the new USB grant.
            val gains = clampGains(config, startupGains, capabilities)
            NativeRsp.openWithAutoIf(
                ticket,
                connection.fileDescriptor,
                nativeProfile,
                config.sampleRate,
                config.frequencyHz,
                gains.lnaState,
                gains.ifReductionDb,
                gains.autoIf,
            )
            val initial = Settings(config, gains)
            applied = initial
            resetAutoStatus(gains)
            rememberGains(gains)
            if (cancelled.get()) return
            val bytes = ByteArray(4032 * 4)
            var lastData = System.nanoTime()
            var checked: Settings? = null
            while (!cancelled.get()) {
                val count = NativeRsp.read(ticket, bytes, metadata)
                refreshAutoStatus()
                if (count > 0) lastData = System.nanoTime()
                check(cancelled.get() || System.nanoTime() - lastData < 5_000_000_000L) {
                    "RSP delivered no IQ for five seconds; stop and reconnect"
                }
                if (count > 0 && !cancelled.get()) {
                    val current = checkNotNull(applied)
                    if (current !== checked) {
                        val declared =
                            if (checked == null) openedCapabilities(nativeProfile, metadata)
                            else capabilities
                        checkProgrammedMode(current.config, declared, metadata)
                        if (checked == null) {
                            capabilities = declared
                            readyCounters =
                                "atReadyDroppedComplex=${metadata[7]} atReadySourceGaps=${metadata[9]} " +
                                    "atReadyUnknownGaps=${metadata[10]} atReadyUsbErrors=${metadata[16]}; "
                            readyWallNs = System.nanoTime()
                            readyCpuMs = android.os.Process.getElapsedCpuTime()
                            listener.onReady(
                                "${capabilities.name} · CS16 · ${hardwareLabel(current.config)} · ${gainLabel(current.gains)}"
                            )
                        }
                        checked = current
                    }
                    listener.onBlock(
                        BorrowedIqBlock(
                            bytes,
                            count,
                            SampleFormat.CS16_LE,
                            metadata[0],
                            if (metadata[2] != 0L) "RSP flags=${metadata[2]}" else null,
                        )
                    )
                }
            }
        } finally {
            finalTiming = processTiming()
            try {
                if (ticket != 0L) NativeRsp.close(ticket, metadata)
            } finally {
                synchronized(lock) { handle = 0L }
                connection?.close()
                owner = null
            }
        }
    }

    // Sample process-wide CPU only at diagnostic checkpoints. Freeze the interval at stop.
    private fun processTiming(): String {
        if (readyWallNs == 0L) return ""
        val wallMs = (System.nanoTime() - readyWallNs) / 1_000_000
        val cpuMs = android.os.Process.getElapsedCpuTime() - readyCpuMs
        return "processCpuMs=$cpuMs elapsedMs=$wallMs; "
    }

    // Read on the acquisition owner. Native fills metadata at each read and on close.
    override fun lossCounters() = UsbLoss(metadata[7], metadata[9], metadata[10], metadata[16])

    fun diagnostics(): String {
        val lastGap =
            if (metadata[22] > 0) " lastGapExpected=${metadata[25]} lastGapReceived=${metadata[26]}"
            else ""
        val last = applied
        val hardware = last?.let { hardwareLabel(it.config) } ?: "awaiting startup"
        return "RSP CS16_LE · $hardware; queue=${metadata[6]}/512 peak=${metadata[14]} " +
            "adcHz=${metadata[3]} deliveredHz=${metadata[4]} filterHz=${metadata[33]}; " +
            readyCounters +
            (finalTiming ?: processTiming()) +
            "droppedComplex=${metadata[7]} droppedPackets=${metadata[8]} startupGaps=${metadata[20]} streamingGaps=${metadata[21]} " +
            "unknownGaps=${metadata[10]} USBerrors=${metadata[16]}; " +
            "counterGapEvents=${metadata[22]} withinUsbTransfer=${metadata[23]} " +
            "unknownCounterJumps=${metadata[24]}$lastGap; " +
            "last successful programming centerHz=${last?.config?.frequencyHz ?: "none"}; " +
            "${last?.let { gainLabel(it.gains) } ?: "requested ${gainLabel(startupGains)}"} " +
            "(no hardware readback)" +
            if (last?.gains?.autoIf == true)
                "; Auto IF state=${metadata[27]} lastConfirmedOrSeedDb=${metadata[28]} " +
                    "commandedDb=${metadata[29]} writes=${metadata[30]} acks=${metadata[31]} holds=${metadata[32]} (since last programming)"
            else ""
    }

    private fun hardwareLabel(config: RadioConfig): String {
        val mode = checkNotNull(capabilities.modeFor(config))
        val filter = checkNotNull(mode.tunerFilterBandwidthHz)
        return "%s · %.3f MHz tuner filter".format(java.util.Locale.ROOT, mode.rateLabel(), filter / 1e6)
    }

    private fun gainLabel(gains: Gains): String =
        "LNA ${gains.lnaState} / IF ${if (gains.autoIf) "auto (seed" else "reduction"} ${gains.ifReductionDb} dB${if (gains.autoIf) ")" else ""} · bias-T off"

    private fun resetAutoStatus(gains: Gains) {
        autoState = -1
        autoConfirmed = -1
        autoCommanded = -1
        autoStatus = if (gains.autoIf) "Auto IF · starting at ${gains.ifReductionDb} dB" else null
    }

    private fun refreshAutoStatus() {
        if (applied?.gains?.autoIf != true) return
        val state = metadata[27]
        val confirmed = metadata[28]
        val commanded = metadata[29]
        if (state == autoState && confirmed == autoConfirmed && commanded == autoCommanded) return
        autoState = state
        autoConfirmed = confirmed
        autoCommanded = commanded
        autoStatus =
            when (state) {
                1L -> "Auto IF · $confirmed dB reduction"
                2L -> "Auto IF · awaiting $commanded dB confirmation (last $confirmed dB)"
                3L -> "Auto IF held · last $confirmed dB; reapply manual/auto to retry"
                else -> "Auto IF status unavailable"
            }
    }

    private fun activeSettings(): Settings {
        check(Thread.currentThread() === owner && handle != 0L && !cancelled.get()) {
            "RSP controls require the running acquisition owner"
        }
        return checkNotNull(applied)
    }

    private fun applySettings(next: Settings) {
        val previous = activeSettings()
        if (next == previous) return
        validateRfSettings(next.config, next.gains)
        NativeRsp.configureWithAutoIf(
            handle,
            next.config.sampleRate,
            next.config.frequencyHz,
            next.gains.lnaState,
            next.gains.ifReductionDb,
            next.gains.autoIf,
        )
        applied = next
        resetAutoStatus(next.gains)
        if (next.gains != previous.gains) rememberGains(next.gains)
    }

    override fun tune(frequencyHz: Long) {
        val current = activeSettings()
        val config = current.config.copy(frequencyHz = frequencyHz)
        applySettings(Settings(config, clampGains(config, current.gains, capabilities)))
    }

    /** Apply both gain values in one acquisition-owner restart. */
    fun setRfGains(gains: Gains) {
        val current = activeSettings()
        applySettings(current.copy(gains = clampGains(current.config, gains, capabilities)))
    }

    override fun setControl(id: String, value: Int?) {
        val gains = activeSettings().gains
        when (id) {
            LNA_CONTROL ->
                applySettings(
                    activeSettings().copy(gains = gains.copy(lnaState = requireNotNull(value)))
                )
            IF_REDUCTION_CONTROL -> setRfGains(gains.copy(ifReductionDb = requireNotNull(value)))
            AUTO_IF_CONTROL -> {
                require(value == 0 || value == 1) { "Auto IF must be off or on" }
                setRfGains(gains.copy(autoIf = value == 1))
            }
            BIAS_T_CONTROL -> require(value == 0) { "RSP bias-T must stay off" }
            else -> throw IllegalArgumentException("Unknown RSP control $id")
        }
    }

    override fun close() {
        cancelled.set(true)
        synchronized(lock) { if (handle != 0L) NativeRsp.cancel(handle) }
    }
}

internal fun receiverInput(source: SdrSource) =
    if (source.capabilities.sampleFormat == SampleFormat.CS16_LE) ReceiverInput.WP1_CS16
    else ReceiverInput.CU8
