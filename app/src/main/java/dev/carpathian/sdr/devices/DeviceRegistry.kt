package dev.carpathian.sdr.devices

import android.content.Context
import android.hardware.usb.UsbDevice
import dev.carpathian.sdr.BuiltInRtlSource
import dev.carpathian.sdr.RspSource
import dev.carpathian.sdr.core.Capabilities
import dev.carpathian.sdr.core.SdrSource

/** USB candidates and source factories. A match is still subject to backend qualification. */
internal object DeviceRegistry {
    private class Entry(
        val vendor: Int,
        val products: Set<Int>,
        val externalDriver: Boolean,
        val capabilities: (UsbDevice) -> Capabilities,
        val create: (Context, UsbDevice, (String) -> Unit) -> SdrSource,
    )

    private val entries = buildList {
        add(
            Entry(
                0x0bda,
                setOf(0x2832, 0x2838),
                externalDriver = true,
                capabilities = BuiltInRtlSource::attachedCapabilities,
                create = ::BuiltInRtlSource,
            )
        )
        add(
            Entry(
                0x1df7,
                setOf(0x3000),
                externalDriver = false,
                capabilities = { RspSource.CAPABILITIES },
            ) { context, device, _ ->
                RspSource(context, device)
            }
        )
        add(
            Entry(
                0x1df7,
                setOf(0x3050),
                externalDriver = false,
                capabilities = { RspSource.RSP1B_CAPABILITIES },
            ) { context, device, _ ->
                RspSource(context, device)
            }
        )
    }

    private fun entry(device: UsbDevice): Entry? =
        entries.firstOrNull { it.vendor == device.vendorId && device.productId in it.products }

    fun capabilities(device: UsbDevice): Capabilities? = entry(device)?.capabilities?.invoke(device)

    fun supports(device: UsbDevice): Boolean = entry(device) != null

    fun supportsExternalDriver(device: UsbDevice): Boolean = entry(device)?.externalDriver == true

    fun create(context: Context, device: UsbDevice, log: (String) -> Unit): SdrSource =
        requireNotNull(entry(device)) { "Unsupported USB receiver" }.create(context, device, log)
}
