package dev.carpathian.sdr

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import dev.carpathian.sdr.core.*
import java.util.concurrent.atomic.AtomicBoolean

internal object NativeRtl {
    init {
        System.loadLibrary("rtl_usb")
    }

    external fun openDevice(fd: Int): Long

    external fun identity(handle: Long): Array<String>

    external fun start(handle: Long, rate: Int, hz: Long, gain: Int)

    external fun read(handle: Long, buffer: ByteArray, metadata: LongArray): Int

    external fun gainCount(handle: Long): Int

    external fun tune(handle: Long, hz: Long): Int

    external fun gain(handle: Long, index: Int): Int

    external fun rateCounters(handle: Long): LongArray

    external fun close(handle: Long): LongArray
}

/**
 * Acquisition thread owns native handle and connection through final cleanup. Stop requests
 * cancellation. Native asynchronous USB transfers remain queued independently of DSP; acquisition
 * waits at most 250 ms for a completed block.
 */
internal class BuiltInRtlSource(
    context: Context,
    private val device: UsbDevice,
    private val log: (String) -> Unit = {},
) : SdrSource, MeasuredUsbSource {
    private val app = context.applicationContext

    override fun freshSource(): SdrSource = BuiltInRtlSource(app, device, log)

    companion object {
        val CAPABILITIES = RtlDeviceProfiles.undiscovered

        internal fun attachedCapabilities(device: UsbDevice): Capabilities {
            val product = device.productLabel()
            val name =
                when {
                    product == null || product.equals("RTL2838UHIDIR", true) ||
                        product.startsWith("Bulk-In", true) -> "RTL-SDR"
                    product.contains("SDR", true) -> product
                    else -> "RTL-SDR · $product"
                }
            return CAPABILITIES.copy(name = name)
        }

        private val hardwareLock = java.util.concurrent.locks.ReentrantLock()
    }

    private val manager = context.applicationContext.getSystemService(UsbManager::class.java)
    private val cancelled = AtomicBoolean()
    private var handle = 0L
    @Volatile private var usbStats = UsbMailboxStats()

    @Volatile private var identity: RtlDeviceIdentity? = null

    private var finalUsbErrors = 0L

    override fun lossCounters(): UsbLoss {
        if (handle == 0L) return UsbLoss(usbStats.droppedComplex, null, null, finalUsbErrors)
        val counters = NativeRtl.rateCounters(handle)
        return UsbLoss(counters[0], null, null, counters[1])
    }

    internal fun diagnostics() = listOfNotNull(identity?.text(), usbStats.text()).joinToString("\n")

    override var capabilities = attachedCapabilities(device)
        private set

    override val digitalAgcOffRequested
        get() = handle != 0L

    override fun stream(config: RadioConfig, listener: SdrSource.Listener) {
        capabilities.validate(config)
        check(!cancelled.get()) { "Source closed" }
        while (!hardwareLock.tryLock(50, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            if (cancelled.get()) return
        }
        try {
            runStream(config, listener)
        } finally {
            hardwareLock.unlock()
        }
    }

    private fun runStream(config: RadioConfig, listener: SdrSource.Listener) {
        if (cancelled.get()) return
        val current = manager.deviceList[device.deviceName]
        check(current?.deviceId == device.deviceId) { "USB device changed; press Start again" }
        log(
            "USB opening ${device.deviceName} id=${device.deviceId} permission=${manager.hasPermission(device)}"
        )
        val connection =
            manager.openDevice(device) ?: error("USB permission missing or device unavailable")
        try {
            if (cancelled.get()) return
            handle = NativeRtl.openDevice(connection.fileDescriptor)
            check(handle != 0L) { "Built-in RTL initialization failed" }
            val found = RtlDeviceIdentity.fromNative(NativeRtl.identity(handle))
            identity = found
            log("RTL identity · ${found.text().replace('\n', ';')}")
            capabilities = RtlDeviceProfiles.capabilities(found, NativeRtl.gainCount(handle))
                .copy(name = capabilities.name)
            capabilities.validate(config)
            if (cancelled.get()) return
            NativeRtl.start(handle, config.sampleRate, config.frequencyHz, config.gainIndex ?: -1)
            log("USB initialized ${device.deviceName}; waiting for first IQ callback")
            if (cancelled.get()) return
            listener.onReady(
                "Built-in RTL-SDR · ${found.tunerName}${if(found.blogV4) " · Blog V4" else ""} · ${(capabilities.gain as GainCapabilities.Indexed).count} gain steps · CU8 · ${checkNotNull(capabilities.modeFor(config)).rateLabel()}"
            )
            val block = ByteArray(32768)
            val metadata = LongArray(14)
            val clock = UsbMailboxClock()
            var firstBlock = true
            while (!cancelled.get()) {
                val count = NativeRtl.read(handle, block, metadata)
                usbStats = UsbMailboxStats.from(metadata)
                if (cancelled.get()) break
                check(count >= 0) {
                    if (count == -1001)
                        "USB callback returned an invalid block size (${metadata[13]} bytes)"
                    else "USB read failed ($count)"
                }
                if (count > 0) {
                    if (firstBlock) {
                        firstBlock = false
                        log(
                            "USB first IQ ${device.deviceName}: bytes=$count firstComplex=${metadata[0]}"
                        )
                    }
                    listener.onBlock(clock.block(block, count, metadata[0]))
                }
            }
        } finally {
            try {
                if (handle != 0L) {
                    val counters = NativeRtl.close(handle)
                    usbStats = UsbMailboxStats.from(counters)
                    finalUsbErrors = counters[14]
                }
            } finally {
                handle = 0
                connection.close()
                log("USB closed ${device.deviceName} id=${device.deviceId}")
            }
        }
    }

    override fun tune(frequencyHz: Long) {
        require(capabilities.sampleRatesAt(frequencyHz).isNotEmpty()) {
            "Frequency outside detected RTL tuner bands"
        }
        check(NativeRtl.tune(handle, frequencyHz) >= 0) { "USB tune failed" }
    }

    override fun setGain(index: Int?) {
        capabilities.gain.validate(index)
        check(NativeRtl.gain(handle, index ?: -1) >= 0) { "USB gain failed" }
    }

    override fun close() {
        cancelled.set(true)
    }
}
