// SPDX-License-Identifier: GPL-3.0-or-later
package dev.carpathian.sdr.rsp;

import android.hardware.usb.*;
import java.util.Locale;

/** Descriptor-only collection: never claims an interface, loads firmware or sends vendor requests. */
public final class UsbIdentity {
    private UsbIdentity() {}
    private static String text(String s) {
        if (s == null) return "unavailable";
        s = s.replaceAll("[\\p{Cntrl}]", " ");
        return s.substring(0, Math.min(256, s.length()));
    }
    public static boolean same(UsbManager m, UsbDevice d) {
        UsbDevice now = m.getDeviceList().get(d.getDeviceName());
        return now != null && now.getDeviceId() == d.getDeviceId()
                && now.getVendorId() == d.getVendorId() && now.getProductId() == d.getProductId();
    }
    record Report(String text, int bcdDevice, boolean bulkIn) {
        boolean supportsProbe() { return bcdDevice >= 0 && bulkIn; }
    }

    static Report report(UsbManager manager, UsbDevice device) {
        int bcdDevice = -1;
        boolean bulkIn = false;
        StringBuilder b = new StringBuilder("Zare RSP descriptor probe 1\n");
        b.append(String.format(Locale.ROOT, "VID:PID=%04X:%04X deviceId=%d path=%s\n",
                device.getVendorId(), device.getProductId(), device.getDeviceId(), text(device.getDeviceName())));
        b.append("Names/IDs do not prove authenticity or board compatibility.\n");
        b.append("permission=").append(manager.hasPermission(device)).append(" present=").append(same(manager, device)).append('\n');
        try {
            b.append("manufacturer=").append(text(device.getManufacturerName())).append('\n');
            b.append("product=").append(text(device.getProductName())).append('\n');
            b.append("serial=").append(text(device.getSerialNumber())).append('\n');
            b.append("version=").append(text(device.getVersion())).append('\n');
        } catch (SecurityException ex) { b.append("Protected strings unavailable before permission.\n"); }
        for (int c = 0; c < Math.min(16, device.getConfigurationCount()); c++) {
            UsbConfiguration cfg = device.getConfiguration(c);
            b.append("configuration=").append(cfg.getId()).append(" maxPower_mA=").append(cfg.getMaxPower())
                    .append(" selfPowered=").append(cfg.isSelfPowered()).append('\n');
            for (int a = 0; a < Math.min(128, cfg.getInterfaceCount()); a++) {
                UsbInterface it = cfg.getInterface(a);
                b.append(" interface=").append(it.getId()).append(" alt=").append(it.getAlternateSetting())
                        .append(" class/sub/protocol=").append(it.getInterfaceClass()).append('/')
                        .append(it.getInterfaceSubclass()).append('/').append(it.getInterfaceProtocol()).append('\n');
                for (int e = 0; e < Math.min(32, it.getEndpointCount()); e++) {
                    UsbEndpoint ep = it.getEndpoint(e);
                    if (it.getId() == 0 && it.getAlternateSetting() == 3
                            && ep.getAddress() == 0x81 && ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK
                            && ep.getMaxPacketSize() == 512) bulkIn = true;
                    String[] names = {"control", "isochronous", "bulk", "interrupt"};
                    b.append(String.format(Locale.ROOT, "  ep=0x%02X %s %s wMaxPacketSizeRaw=%d interval=%d\n",
                            ep.getAddress(), ep.getDirection() == UsbConstants.USB_DIR_IN ? "IN" : "OUT",
                            names[ep.getType() & 3], ep.getMaxPacketSize(), ep.getInterval()));
                }
            }
        }
        // openDevice uses this app's granted FD. rawDescriptors is Android's descriptor bytes;
        // no interface claim/alternate change/controlTransfer is made by this probe.
        if (manager.hasPermission(device) && same(manager, device)) {
            UsbDeviceConnection con = manager.openDevice(device);
            if (con == null) b.append("openDevice failed: detached or permission lost\n");
            else try {
                byte[] raw = con.getRawDescriptors();
                if (raw != null) {
                    b.append("rawDescriptorBytes=").append(raw.length).append('\n');
                    if (raw.length >= 18 && raw[0] == 18 && raw[1] == 1) {
                        bcdDevice = (raw[12] & 255) | (raw[13] & 255) << 8;
                        b.append(String.format(Locale.ROOT, "bcdDevice=0x%04X\n", bcdDevice));
                    }
                    for (int n = 0; n < Math.min(raw.length, 8192); n++) {
                        b.append(String.format(Locale.ROOT, "%02X", raw[n] & 255));
                        if ((n & 31) == 31) b.append('\n');
                    }
                    if (raw.length > 8192) b.append("\nTRUNCATED at 8192 descriptor bytes");
                    b.append('\n');
                }
            } finally { con.close(); }
        }
        b.append("Descriptor collection only: no firmware/tune/gain/GPIO writes issued by this collection.\n");
        return new Report(b.substring(0, Math.min(32768, b.length())), bcdDevice, bulkIn);
    }
}
