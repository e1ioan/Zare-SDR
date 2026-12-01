// SPDX-License-Identifier: GPL-3.0-or-later
package dev.carpathian.sdr.rsp;

import android.hardware.usb.*;
import android.os.SystemClock;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/** One worker owns create/open/read/configure/close and the Android connection.
 * cancel() is prompt and may run anywhere. All callbacks run on the owner worker.
 * Caller must stop the normal receiver before launching this isolated probe.
 */
public final class RspProbeSession implements AutoCloseable {
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    public interface Listener {
        /** Borrowed CS16_LE I/Q, 4 bytes/complex, max 4032 complex. Copy to retain. */
        default void block(byte[] data, int bytes, long[] metadata) throws Exception {}
        default void status(String text) {}
        default void spectrum(float[] bins, long centerHz) {}
        void ended(String text, long[] finalMetadata);
    }
    public static final class Config {
        public final int rate, lna, ifReduction;
        public final long hz;
        public Config(int rate, long hz, int lna, int ifReduction) {
            this.rate = rate; this.hz = hz; this.lna = lna; this.ifReduction = ifReduction;
            if ((rate != 2000000) || hz < 1000 || hz > 2000000000L
                    || lna < 0 || lna > 9
                    || ifReduction < 20 || ifReduction > 59) throw new IllegalArgumentException("Invalid RSP probe settings");
        }
    }
    private final UsbManager manager;
    private final UsbDevice device;
    private final Listener listener;
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final AtomicBoolean started = new AtomicBoolean();
    private final ArrayBlockingQueue<Config> commands = new ArrayBlockingQueue<>(4);
    private final Object handleLock = new Object();
    private long handle;
    private boolean previewEnabled;
    public void enablePreview() { if(started.get())throw new IllegalStateException("Already started");previewEnabled=true; }
    public RspProbeSession(UsbManager manager, UsbDevice device, Listener listener) {
        this.manager = manager; this.device = device; this.listener = listener;
    }
    /** Only call after board qualification; true is NOT inferred from descriptors. */
    public void startQualifiedRsp1a(Config config, int seconds, boolean firmwareOnly) {
        startQualified(config, seconds, firmwareOnly, 1, 0x3000);
    }
    /** Explicit first hardware qualification of the genuine RSP1B. */
    public void startQualifiedRsp1b(Config config, int seconds, boolean firmwareOnly) {
        startQualified(config, seconds, firmwareOnly, 2, 0x3050);
    }
    private void startQualified(Config config, int seconds, boolean firmwareOnly, int profile, int pid) {
        if (device.getVendorId() != 0x1df7 || device.getProductId() != pid)
            throw new IllegalArgumentException("USB identity does not match selected RSP model");
        if (seconds < 1 || seconds > 600) throw new IllegalArgumentException("Probe duration 1..600 seconds");
        if (!started.compareAndSet(false, true)) throw new IllegalStateException("Probe is single-use");
        if (!BUSY.compareAndSet(false, true)) throw new IllegalStateException("RSP probe already running");
        try {
            new Thread(() -> run(config, seconds, firmwareOnly, profile), "Zare-RSP-probe").start();
        } catch (Throwable error) { BUSY.set(false); throw error; }
    }
    /** Bounded command mailbox; false means rejected, never silently overwrite a request. */
    public boolean configure(Config config) { return started.get() && !stopped.get() && commands.offer(config); }
    private void run(Config initial, int seconds, boolean firmwareOnly, int profile) {
        UsbDeviceConnection connection = null;
        long ticket = 0;
        long[] metadata = new long[22];
        String outcome = "Stopped";
        String startupCheckpoint = "";
        PreviewAudio playback=null;
        long dspNanos=0;
        try {
            if (stopped.get()) return;
            if (!UsbIdentity.same(manager, device) || !manager.hasPermission(device))
                throw new IOException("Device changed or permission missing; identify and grant again");
            connection = manager.openDevice(device);
            if (connection == null) throw new IOException("Android could not open USB device");
            ticket = NativeRsp.create();
            synchronized (handleLock) { handle = ticket; if (stopped.get()) NativeRsp.cancel(ticket); }
            if (stopped.get()) return;
            if (firmwareOnly) {
                NativeRsp.uploadFirmware(ticket, connection.getFileDescriptor(), profile);
                outcome = "RAM firmware sent. Wait for re-enumeration, identify and grant the NEW device. No auto-reopen.";
                return;
            }
            if (profile == 2 && previewEnabled)
                NativeRsp.openFm(ticket, connection.getFileDescriptor(), profile, initial.rate, initial.hz, initial.lna, initial.ifReduction, false);
            else
                NativeRsp.open(ticket, connection.getFileDescriptor(), profile, initial.rate, initial.hz, initial.lna, initial.ifReduction);
            listener.status("Streaming CS16_LE at " + initial.rate + " complex/s; no resampling");
            byte[] bytes = new byte[4032 * 4];
            float[] pcm=new float[101], bins=new float[1024];
            if(previewEnabled)playback=new PreviewAudio();
            long nextSpectrum=0;
            long streamStart = SystemClock.elapsedRealtime();
            long end = streamStart + seconds * 1000L;
            long nextStatus = 0, delivered = 0;
            int minBlock = Integer.MAX_VALUE, maxBlock = 0;
            while (!stopped.get() && SystemClock.elapsedRealtime() < end) {
                if (playback != null && !playback.error.isEmpty()) throw new IOException(playback.error);
                Config c = commands.poll();
                if (c != null) {
                    if (playback != null) playback.boundary();
                    NativeRsp.configure(ticket, c.rate, c.hz, c.lna, c.ifReduction);
                }
                int count = NativeRsp.read(ticket, bytes, metadata);
                if (stopped.get()) break;
                if (count > 0) {
                    delivered += count / 4; minBlock = Math.min(minBlock, count / 4);
                    maxBlock = Math.max(maxBlock, count / 4); listener.block(bytes, count, metadata);
                    if(playback!=null){
                        long t=System.nanoTime();int n=NativeRsp.preview(ticket,bytes,count,(int)metadata[2],pcm,bins);dspNanos+=System.nanoTime()-t;
                        if(metadata[2]!=0)playback.boundary();playback.offer(pcm,n);
                        if(SystemClock.elapsedRealtime()>=nextSpectrum){listener.spectrum(bins.clone(),metadata[18]);nextSpectrum=SystemClock.elapsedRealtime()+100;}
                    }
                }
                if (SystemClock.elapsedRealtime() >= nextStatus) {
                    String status = "CS16_LE delivered=" + delivered + " queue=" + metadata[6]
                            + "/512 dropped=" + metadata[7] + " sourceCounterGaps=" + metadata[9]
                            + " startupCounterGaps=" + metadata[20] + " streamingCounterGaps=" + metadata[21]
                            + " previewDspWallNs=" + dspNanos + " audioDropped=" + (playback==null?0:playback.dropped.get())
                            + " unknownGaps=" + metadata[10] + " USB errors=" + metadata[16]
                            + " callbacks=" + (maxBlock == 0 ? 0 : minBlock) + ".." + maxBlock
                            + " producer/unpackWallNs=" + metadata[15] + "/" + metadata[19]
                            + String.format(Locale.ROOT, " framing/input=%.2f%% unpack/delivered=%.2f%% observed=%.0f complex/s",
                                metadata[5] == 0 ? 0.0 : metadata[15] * 100.0 / (metadata[5] * 252.0 / initial.rate * 1e9),
                                delivered == 0 ? 0.0 : metadata[19] * 100.0 / (delivered * 1.0 / initial.rate * 1e9),
                                delivered * 1000.0 / Math.max(1, SystemClock.elapsedRealtime() - streamStart));
                    long elapsed = SystemClock.elapsedRealtime() - streamStart;
                    if (profile == 2 && startupCheckpoint.isEmpty() && elapsed >= 10000)
                        startupCheckpoint = "Startup checkpoint at " + elapsed + " ms after stream open: " + status;
                    listener.status(status);
                    nextStatus = SystemClock.elapsedRealtime() + 1000;
                }
            }
            outcome = (stopped.get() ? "Stopped" : "Timed probe complete") + "; delivered=" + delivered
                    + "; callbackComplex=" + (maxBlock == 0 ? 0 : minBlock) + ".." + maxBlock;
        } catch (Exception | LinkageError ex) { outcome = stopped.get() ? "Cancelled" : ex.toString(); }
        finally {
            if(playback!=null){outcome+="; previewDspWallNs="+dspNanos+"; audioDropped="+playback.dropped.get()+"; audioError="+playback.error;playback.close();}
            if (!startupCheckpoint.isEmpty()) outcome += "\n" + startupCheckpoint;
            try { if (ticket != 0) NativeRsp.close(ticket, metadata); }
            catch (Exception | LinkageError ex) { outcome += "; cleanup: " + ex; }
            synchronized (handleLock) { handle = 0; }
            if (connection != null) connection.close();
            commands.clear(); stopped.set(true); BUSY.set(false);
            listener.ended(outcome, metadata.clone());
        }
    }
    @Override public void close() {
        stopped.set(true);
        synchronized (handleLock) { if (handle != 0) NativeRsp.cancel(handle); }
    }
}
