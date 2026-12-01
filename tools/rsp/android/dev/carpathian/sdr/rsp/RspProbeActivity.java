// SPDX-License-Identifier: GPL-3.0-or-later
package dev.carpathian.sdr.rsp;

import android.app.*;
import android.content.*;
import android.hardware.usb.*;
import android.os.*;
import android.widget.*;
import android.media.*;
import java.util.concurrent.atomic.*;
import java.util.*;
import java.util.concurrent.*;

/** Integration-built diagnostic screen. No main receiver wiring and no automatic profile choice. */
public final class RspProbeActivity extends Activity {
    // Experimental test enabled for the user-reported SDRUno-working board (2026-11-08).
    // MSi2500/MSi001 photos and matching descriptors support testing, not authenticity.
    private static final boolean QUALIFIED_RSP1A = true;
    private UsbManager manager;
    private LinearLayout devices;
    private TextView report;
    private UsbDevice selected, pendingDevice;
    private PendingIntent pendingIntent;
    private String permissionAction;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile boolean destroyed;
    private RspProbeSession session;
    private long generation;
    private boolean collecting;
    private String identityReport = "";
    private EditText frequency, lna, ifReduction;
    private PreviewSpectrum spectrumView;
    private boolean previewRunning;
    private AudioFocusRequest focus;
    private final AtomicReference<float[]> latestSpectrum=new AtomicReference<>();
    private final AtomicBoolean spectrumPosted=new AtomicBoolean();
    private volatile long spectrumHz;
    private final Runnable permissionTimeout = () -> finishPermission(false, "Permission timed out");
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (Objects.equals(i.getAction(), permissionAction) && pendingDevice != null)
                finishPermission(UsbIdentity.same(manager, pendingDevice) && manager.hasPermission(pendingDevice), "Permission denied or device changed");
            else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(i.getAction())) {
                if (selected != null && !UsbIdentity.same(manager, selected)) {
                    ++generation; stop(); report.setText("Selected USB device detached. Reconnect, identify and grant again.");
                }
                if (pendingDevice != null && !UsbIdentity.same(manager, pendingDevice)) finishPermission(false, "Device detached while waiting for permission");
                refresh();
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(i.getAction())) refresh();
        }
    };
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        manager = getSystemService(UsbManager.class);
        permissionAction = getPackageName() + ".RSP_PROBE_PERMISSION." + UUID.randomUUID();
        LinearLayout body = new LinearLayout(this); body.setOrientation(LinearLayout.VERTICAL); body.setPadding(20, 20, 20, 20);
        TextView heading = new TextView(this); heading.setText("RSP1A experimental test\nStop the normal receiver before using this probe. Bias-T stays off."); body.addView(heading);
        Button refresh = new Button(this); refresh.setText("Refresh USB devices"); refresh.setOnClickListener(v -> refresh()); body.addView(refresh);
        devices = new LinearLayout(this); devices.setOrientation(LinearLayout.VERTICAL); body.addView(devices);
        frequency=new EditText(this);frequency.setSingleLine();frequency.setHint("FM frequency MHz");frequency.setText("100.0");frequency.setInputType(8194);body.addView(frequency);
        LinearLayout gains=new LinearLayout(this);
        lna=new EditText(this);lna.setSingleLine();lna.setHint("LNA 0–9");lna.setText("3");lna.setInputType(2);gains.addView(lna,new LinearLayout.LayoutParams(0,-2,1));
        ifReduction=new EditText(this);ifReduction.setSingleLine();ifReduction.setHint("IF reduction 20–59");ifReduction.setText("50");ifReduction.setInputType(2);gains.addView(ifReduction,new LinearLayout.LayoutParams(0,-2,1));body.addView(gains);
        Button apply=new Button(this);apply.setText("Apply frequency / gain");apply.setOnClickListener(v -> {if(session==null||!previewRunning){report.setText("Start the FM preview first.");return;}try{if(!session.configure(previewConfig()))report.setText("Configuration queue busy; retry.");}catch(RuntimeException e){report.setText("Enter 87.5–108 MHz, LNA 0–9, IF reduction 20–59.");}});body.addView(apply);
        spectrumView=new PreviewSpectrum(this);body.addView(spectrumView,new LinearLayout.LayoutParams(-1,230));
        Button preview=new Button(this);preview.setText("FM audio + spectrum · 5 min");preview.setOnClickListener(v -> start(false,300,true));body.addView(preview);
        Button copy = new Button(this); copy.setText("Copy report"); copy.setOnClickListener(v -> getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("RSP USB report", report.getText()))); body.addView(copy);
        Button stop = new Button(this); stop.setText("Stop probe"); stop.setOnClickListener(v -> stop()); body.addView(stop);
        if (QUALIFIED_RSP1A) {
            Button firmware = new Button(this); firmware.setText("Load RSP1A RAM firmware"); firmware.setOnClickListener(v -> start(true, 60)); body.addView(firmware);
            Button stream = new Button(this); stream.setText("RSP1A stream · 60 s"); stream.setOnClickListener(v -> start(false, 60)); body.addView(stream);
            Button longer = new Button(this); longer.setText("RSP1A stream · 5 min"); longer.setOnClickListener(v -> start(false, 300)); body.addView(longer);
        }
        report = new TextView(this); report.setTextIsSelectable(true); report.setText("Identify the receiver first. Firmware and streaming start only when you press their buttons.");
        body.addView(report,new LinearLayout.LayoutParams(-1,-2)); ScrollView page=new ScrollView(this);page.addView(body);setContentView(page);
        IntentFilter filter = new IntentFilter(permissionAction); filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED); filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(receiver, filter);
        refresh();
    }
    private void refresh() {
        devices.removeAllViews();
        ArrayList<UsbDevice> list = new ArrayList<>(manager.getDeviceList().values());
        list.sort(Comparator.comparing(UsbDevice::getDeviceName));
        for (UsbDevice d : list.subList(0, Math.min(16, list.size()))) {
            Button button = new Button(this);
            button.setText(String.format(Locale.ROOT, "Identify %04X:%04X · id %d", d.getVendorId(), d.getProductId(), d.getDeviceId()));
            button.setOnClickListener(v -> identify(d)); devices.addView(button);
        }
        if (list.isEmpty()) {TextView none = new TextView(this);none.setText("No USB device attached");devices.addView(none);}
    }
    private void identify(UsbDevice d) {
        if (session != null) { report.setText("Wait for the current probe to finish closing."); return; }
        ++generation; clearPermission(); selected = d; identityReport = "";
        if (manager.hasPermission(d)) { collect(d); return; }
        pendingDevice = d;
        pendingIntent = PendingIntent.getBroadcast(this, 0, new Intent(permissionAction).setPackage(getPackageName()), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        main.postDelayed(permissionTimeout, 60000);
        report.setText("Waiting for Android USB permission…");
        try { manager.requestPermission(d, pendingIntent); }
        catch (RuntimeException e) { finishPermission(false, e.toString()); }
    }
    private void clearPermission() {
        main.removeCallbacks(permissionTimeout); pendingDevice = null;
        if (pendingIntent != null) { pendingIntent.cancel(); pendingIntent = null; }
    }
    private void finishPermission(boolean granted, String error) {
        UsbDevice d = pendingDevice; if (d == null) return; clearPermission();
        if (granted) collect(d); else report.setText(error + "\nNo interface claimed or hardware controls sent.");
    }
    private void collect(UsbDevice d) {
        long token = generation; collecting = true;
        worker.execute(() -> {
            String value;
            try { value = UsbIdentity.report(manager, d); }
            catch (RuntimeException e) { value = "Descriptor read failed: " + e; }
            String text = value;
            main.post(() -> { if (!destroyed && generation == token) { collecting = false; identityReport = text; report.setText(text); } });
        });
    }
    private RspProbeSession.Config previewConfig(){double mhz=Double.parseDouble(frequency.getText().toString());if(!Double.isFinite(mhz)||mhz<87.5||mhz>108)throw new IllegalArgumentException();return new RspProbeSession.Config(2000000,Math.round(mhz*1e6),Integer.parseInt(lna.getText().toString()),Integer.parseInt(ifReduction.getText().toString()));}
    private void start(boolean firmwareOnly, int seconds) { start(firmwareOnly,seconds,false); }
    private void start(boolean firmwareOnly, int seconds, boolean preview) {
        if (!QUALIFIED_RSP1A || selected == null || session != null || collecting || pendingDevice != null) return;
        if (identityReport.isEmpty() || !UsbIdentity.same(manager, selected) || !manager.hasPermission(selected)) {
            report.setText("Identify the currently attached receiver and grant permission first."); return;
        }
        if (selected.getVendorId() != 0x1df7 || selected.getProductId() != 0x3000) {
            report.setText("This experimental profile requires 1DF7:3000. Other boards remain identification-only."); return;
        }
        RspProbeSession.Config settings=new RspProbeSession.Config(2000000,100000000,3,50);
        if(preview){try{settings=previewConfig();}catch(RuntimeException e){report.setText("Enter an FM frequency from 87.5 to 108 MHz.");return;}
            focus=new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()).setOnAudioFocusChangeListener(change -> {if(change<=0)stop();}).build();
            if(getSystemService(AudioManager.class).requestAudioFocus(focus)!=AudioManager.AUDIOFOCUS_REQUEST_GRANTED){report.setText("Audio focus unavailable.");focus=null;return;}
        }
        previewRunning=preview;
        final String context = identityReport + "\nExperimental RSP1A test; SDRUno-working clone, not authenticated.\n";
        long token = ++generation;
        report.setText(context + (firmwareOnly ? "Loading volatile RAM firmware…" : "Opening 2.000 MS/s CS16_LE probe…"));
        session = new RspProbeSession(manager, selected, new RspProbeSession.Listener() {
            @Override public void status(String text) { main.post(() -> {if (!destroyed && generation == token) report.setText(context + text);}); }
            @Override public void spectrum(float[] bins,long hz) {
                latestSpectrum.set(bins);spectrumHz=hz;
                if(spectrumPosted.compareAndSet(false,true))main.post(() -> {float[] last=latestSpectrum.getAndSet(null);spectrumPosted.set(false);if(!destroyed&&generation==token&&last!=null)spectrumView.update(last,spectrumHz);});
            }
            @Override public void ended(String text, long[] counters) { main.post(() -> {
                // This screen never starts a replacement while session is non-null.
                session = null;previewRunning=false;releaseFocus();
                if (!destroyed && generation == token) {
                    report.setText(context + text + "\nmetadata ABI1+gapSplit=" + Arrays.toString(counters));
                    if (firmwareOnly) { selected = null; identityReport = ""; refresh(); }
                }
            }); }
        });
        try { if(preview)session.enablePreview();session.startQualifiedRsp1a(settings,seconds,firmwareOnly); }
        catch (RuntimeException e) {session = null;previewRunning=false;releaseFocus();report.setText(e.toString());}
    }
    private void releaseFocus(){if(focus!=null){getSystemService(AudioManager.class).abandonAudioFocusRequest(focus);focus=null;}}
    @Override protected void onStop(){if(previewRunning)stop();super.onStop();}
    private void stop() { clearPermission(); if (session != null) session.close(); }
    @Override protected void onDestroy() {
        destroyed = true; ++generation; stop();releaseFocus(); unregisterReceiver(receiver); worker.shutdown();
        // Session shutdown is on its acquisition worker, never a UI join.
        super.onDestroy();
    }
}
