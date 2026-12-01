// SPDX-License-Identifier: GPL-3.0-or-later
package dev.carpathian.sdr.rsp;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import dev.carpathian.sdr.BuildConfig;
import dev.carpathian.sdr.UsbIdentificationAccess;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/** Experimental RSP stream probe with exclusive ownership of the app USB path. */
public final class UsbIdentificationActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private UsbManager manager;
    private LinearLayout devices;
    private TextView report;
    private UsbDevice selected, pendingDevice;
    private UsbIdentity.Report identity;
    private String identityReport = "";
    private RspProbeSession session;
    private boolean loadingFirmware;
    private Button firmwareButton, streamButton, longStreamButton, stopButton;
    private Button previewButton, applyButton;
    private EditText frequency, lna, ifReduction;
    private PreviewSpectrum spectrum;
    private boolean previewRunning;
    private String previewStopReason = "";
    private AudioFocusRequest focus;
    private record SpectrumFrame(float[] bins, long centerHz) {}
    private final AtomicReference<SpectrumFrame> latestSpectrum = new AtomicReference<>();
    private PendingIntent permissionIntent;
    private String permissionAction;
    private long generation;
    private boolean collecting, destroyed, ownsLease, registered;
    private final Runnable permissionTimeout = () -> finishPermission(false, "Permission timed out. Try Identify again.");
    private final Runnable awaitReceiver = new Runnable() {
        @Override public void run() {
            if (destroyed) return;
            if (UsbIdentificationAccess.ready()) {
                refresh();
                if (report.getText().length() == 0 || report.getText().toString().startsWith("Waiting for receiver")) report.setText("Identify the receiver to enable RSP1A / RSP1B diagnostics.");
            } else {
                report.setText("Waiting for receiver to close…");
                main.postDelayed(this, 100);
            }
        }
    };
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (permissionAction.equals(intent.getAction())) {
                if (pendingDevice != null && intent.getLongExtra("request", -1) == generation)
                    finishPermission(UsbIdentity.same(manager, pendingDevice) && manager.hasPermission(pendingDevice),
                        "Permission denied or device changed. Try Identify again.");
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction())) {
                if (selected != null && !UsbIdentity.same(manager, selected)) {
                    ++generation;
                    clearPermission();
                    selected = null;
                    identity = null;
                    if (session == null) {
                        report.setText("USB device detached. Reconnect and identify again.");
                    } else if (!loadingFirmware) {
                        session.close();
                    }
                    updateControls();
                }
                refresh();
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) refresh();
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        ownsLease = UsbIdentificationAccess.begin();
        if (!ownsLease) {
            Toast.makeText(this, "Previous USB identification is closing. Try again.", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        manager = getSystemService(UsbManager.class);
        permissionAction = getPackageName() + ".RSP_ID_PERMISSION." + UUID.randomUUID();
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(16 * getResources().getDisplayMetrics().density);
        body.setPadding(pad, pad, pad, pad);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(body);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                body.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom);
            } else {
                body.setPadding(pad + insets.getSystemWindowInsetLeft(), pad + insets.getSystemWindowInsetTop(),
                    pad + insets.getSystemWindowInsetRight(), pad + insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        TextView heading = new TextView(this);
        heading.setText("RSP1A / RSP1B USB diagnostics"); heading.setTextSize(21); body.addView(heading);
        button(body, "Close", this::finish);
        button(body, "Refresh USB devices", this::refresh);
        devices = new LinearLayout(this); devices.setOrientation(LinearLayout.VERTICAL); body.addView(devices);
        button(body, "Copy report", () -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Zare USB report", report.getText()));
            Toast.makeText(this, "Report copied", Toast.LENGTH_SHORT).show();
        });
        firmwareButton = button(body, "Load RSP1A RAM firmware", () -> startProbe(true, 60));
        streamButton = button(body, "RSP1A stream · 60 s", () -> startProbe(false, 60));
        longStreamButton = button(body, "RSP1A stream · 5 min", () -> startProbe(false, 300));
        stopButton = button(body, "Stop probe", () -> {
            if (session != null) session.close();
        });
        int number = InputType.TYPE_CLASS_NUMBER;
        frequency = numericField(body, "Frequency (MHz) · FM preview / RSP1B raw test", "100.0",
            number | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        lna = numericField(body, "LNA state (0–9)", "3", number);
        ifReduction = numericField(body, "IF reduction in dB (20–59)", "50", number);
        if (state != null) {
            frequency.setText(state.getString("frequency", "100.0"));
            lna.setText(state.getString("lna", "3"));
            ifReduction.setText(state.getString("ifReduction", "50"));
        }
        previewButton = button(body, "FM audio + spectrum · 5 min", () -> startProbe(false, 300, true));
        applyButton = button(body, "Apply frequency / gain", this::applyPreviewConfig);
        spectrum = new PreviewSpectrum(this);
        body.addView(spectrum, new LinearLayout.LayoutParams(-1, Math.round(160 * getResources().getDisplayMetrics().density)));
        updateControls();
        report = new TextView(this); report.setTextIsSelectable(true); report.setTextSize(13);
        if (state != null) report.setText(state.getString("report", ""));
        body.addView(report);
        setContentView(scroll);
        scroll.requestApplyInsets();
        IntentFilter filter = new IntentFilter(permissionAction);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(receiver, filter);
        registered = true;
        awaitReceiver.run();
    }

    private Button button(LinearLayout parent, String text, Runnable action) {
        Button button = new Button(this); button.setText(text); button.setAllCaps(false);
        button.setOnClickListener(v -> action.run()); parent.addView(button);
        return button;
    }

    private EditText numericField(LinearLayout body, String label, String initial, int inputType) {
        TextView heading = new TextView(this);
        heading.setText(label);
        body.addView(heading);
        EditText input = new EditText(this);
        input.setSingleLine();
        input.setInputType(inputType);
        input.setText(initial);
        body.addView(input);
        return input;
    }

    private void refresh() {
        devices.removeAllViews();
        if (!UsbIdentificationAccess.ready()) return;
        ArrayList<UsbDevice> list = new ArrayList<>(manager.getDeviceList().values());
        list.sort(Comparator.comparing(UsbDevice::getDeviceName));
        for (UsbDevice device : list.subList(0, Math.min(16, list.size()))) {
            button(devices, String.format(Locale.ROOT, "Identify %04X:%04X · id %d",
                device.getVendorId(), device.getProductId(), device.getDeviceId()), () -> identify(device));
        }
        if (list.isEmpty()) {
            TextView none = new TextView(this); none.setText("No USB device attached"); devices.addView(none);
        }
    }

    private void identify(UsbDevice device) {
        if (destroyed || collecting || session != null || !UsbIdentificationAccess.ready()) return;
        ++generation; clearPermission(); selected = device;
        identity = null;
        updateControls();
        if (!UsbIdentity.same(manager, device)) { report.setText("Device changed. Refresh and identify again."); return; }
        if (manager.hasPermission(device)) { collect(device); return; }
        pendingDevice = device;
        permissionIntent = PendingIntent.getBroadcast(this, 0, new Intent(permissionAction).setPackage(getPackageName()).putExtra("request", generation),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        main.postDelayed(permissionTimeout, 60000);
        report.setText("Waiting for Android USB permission…");
        try { manager.requestPermission(device, permissionIntent); }
        catch (RuntimeException error) { finishPermission(false, error.toString()); }
    }

    private void clearPermission() {
        main.removeCallbacks(permissionTimeout); pendingDevice = null;
        if (permissionIntent != null) { permissionIntent.cancel(); permissionIntent = null; }
    }

    private void finishPermission(boolean granted, String error) {
        UsbDevice device = pendingDevice; if (device == null) return;
        clearPermission();
        if (granted) collect(device); else report.setText(error);
    }

    private void collect(UsbDevice device) {
        final long token = generation;
        collecting = true;
        report.setText("Reading USB descriptors…");
        worker.execute(() -> {
            UsbIdentity.Report result = null;
            String failure = "";
            try {
                result = UsbIdentity.report(manager, device);
            } catch (RuntimeException error) {
                failure = "Descriptor read failed: " + error;
            }
            UsbIdentity.Report descriptors = result;
            String value = descriptors == null ? failure
                : "Zare " + BuildConfig.VERSION_NAME + " · " + Build.MANUFACTURER + " " + Build.MODEL
                    + " · Android " + Build.VERSION.RELEASE + " API " + Build.VERSION.SDK_INT + "\n"
                    + descriptors.text();
            main.post(() -> {
                collecting = false;
                if (!destroyed && token == generation) {
                    identity = descriptors;
                    identityReport = value;
                    report.setText(value);
                    updateControls();
                }
                releaseWhenClosed();
            });
        });
    }

    private boolean canProbe() {
        return selected != null && identity != null && identity.supportsProbe()
            && selected.getVendorId() == 0x1df7 && (selected.getProductId() == 0x3000 || isRsp1b())
            && (!isRsp1b() || identity.bcdDevice() == 0x0200 || identity.bcdDevice() == 0x0300 || identity.bcdDevice() == 0x0301)
            && session == null && !collecting && pendingDevice == null;
    }

    private boolean isRsp1b() {
        return selected != null && selected.getVendorId() == 0x1df7 && selected.getProductId() == 0x3050;
    }

    private void updateControls() {
        boolean available = canProbe();
        String model = isRsp1b() ? "RSP1B" : "RSP1A";
        firmwareButton.setText("Load " + model + " RAM firmware");
        streamButton.setText(model + (isRsp1b() ? " raw test" : " stream") + " · 60 s");
        longStreamButton.setText(model + (isRsp1b() ? " raw test" : " stream") + " · 5 min");
        firmwareButton.setEnabled(available && identity.bcdDevice() == 0x0200);
        streamButton.setEnabled(available && identity.bcdDevice() != 0x0200);
        longStreamButton.setEnabled(streamButton.isEnabled());
        previewButton.setEnabled(streamButton.isEnabled());
        applyButton.setEnabled(previewRunning && session != null);
        stopButton.setEnabled(session != null && !loadingFirmware);
    }

    private RspProbeSession.Config previewConfig() {
        double mhz = Double.parseDouble(frequency.getText().toString().trim().replace(',', '.'));
        if (!Double.isFinite(mhz) || mhz < 87.5 || mhz > 108.0)
            throw new IllegalArgumentException("Frequency outside the FM band");
        RspProbeSession.Config config = new RspProbeSession.Config(2_000_000, Math.round(mhz * 1_000_000),
            Integer.parseInt(lna.getText().toString().trim()),
            Integer.parseInt(ifReduction.getText().toString().trim()));
        if (isRsp1b() && (config.lna != 3 || config.ifReduction != 50))
            throw new IllegalArgumentException("RSP1B initial qualification requires LNA 3 and IF reduction 50 dB");
        return config;
    }

    private RspProbeSession.Config rsp1bRawConfig() {
        double mhz = Double.parseDouble(frequency.getText().toString().trim().replace(',', '.'));
        if (!Double.isFinite(mhz) || mhz < 0.001 || mhz > 2000.0)
            throw new IllegalArgumentException("RSP1B raw test frequency outside 0.001–2000 MHz");
        long hz = Math.round(mhz * 1_000_000);
        int lnaState = Integer.parseInt(lna.getText().toString().trim());
        int maxLna = hz < 50_000_000 ? 6 : hz >= 1_000_000_000 ? 8 : 9;
        if (lnaState < 0 || lnaState > maxLna)
            throw new IllegalArgumentException("RSP1B raw test LNA must be 0–" + maxLna + " at this frequency");
        return new RspProbeSession.Config(2_000_000, hz, lnaState,
            Integer.parseInt(ifReduction.getText().toString().trim()));
    }

    private String previewSettingsHelp() {
        return isRsp1b() ? "Enter 87.5–108 MHz, LNA 3 and IF reduction 50 dB (RSP1B first test)."
            : "Enter 87.5–108 MHz, LNA 0–9 and IF reduction 20–59.";
    }

    private void applyPreviewConfig() {
        if (!previewRunning || session == null) return;
        try {
            if (!session.configure(previewConfig()))
                report.setText(identityReport + "\nConfiguration queue busy or probe closing.");
        } catch (IllegalArgumentException error) {
            report.setText(identityReport + "\n" + previewSettingsHelp());
        }
    }

    private boolean requestPreviewFocus(long token) {
        AudioManager manager = getSystemService(AudioManager.class);
        AudioFocusRequest request = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(change -> {
                if (change < 0 && generation == token) stopPreview("Audio focus lost");
            }, main)
            .build();
        if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false;
        focus = request;
        return true;
    }

    private void releaseFocus() {
        AudioFocusRequest request = focus;
        focus = null;
        if (request != null) getSystemService(AudioManager.class).abandonAudioFocusRequest(request);
    }

    private void stopPreview(String reason) {
        if (!previewRunning || session == null) return;
        previewStopReason = reason;
        session.close();
        applyButton.setEnabled(false);
    }

    private void startProbe(boolean firmware, int seconds) {
        startProbe(firmware, seconds, false);
    }

    private void startProbe(boolean firmware, int seconds, boolean preview) {
        if (!canProbe() || firmware != (identity.bcdDevice() == 0x0200)
                || !UsbIdentificationAccess.ready()) return;
        if (!UsbIdentity.same(manager, selected) || !manager.hasPermission(selected)) {
            identity = null;
            updateControls();
            report.setText("Device changed. Identify and grant permission again.");
            return;
        }

        RspProbeSession.Config config;
        try {
            config = preview ? previewConfig() : isRsp1b() && !firmware ? rsp1bRawConfig()
                : new RspProbeSession.Config(2_000_000, 100_000_000, 3, 50);
        } catch (IllegalArgumentException error) {
            report.setText(identityReport + "\n" + (isRsp1b() && !preview ? error.getMessage() : previewSettingsHelp()));
            return;
        }
        long token = ++generation;
        if (preview && !requestPreviewFocus(token)) {
            report.setText(identityReport + "\nAudio focus unavailable. Keep this screen in the foreground.");
            return;
        }
        loadingFirmware = firmware;
        previewRunning = preview;
        previewStopReason = "";
        if (preview) {
            float[] empty = new float[1024];
            Arrays.fill(empty, -140f);
            spectrum.update(empty, config.hz);
        }
        boolean rsp1b = isRsp1b();
        String model = rsp1b ? "RSP1B" : "RSP1A";
        String context = identityReport + "\n" + (preview ? model + " FM preview" : model + " raw test")
            + String.format(Locale.ROOT, " · start %.3f MHz · 2.000 MS/s CS16_LE · LNA %d · IF reduction %d dB · bias-T off\n",
                config.hz / 1e6, config.lna, config.ifReduction);
        report.setText(context + (firmware ? "Sending volatile RAM firmware…" : "Opening probe…"));
        session = new RspProbeSession(manager, selected, new RspProbeSession.Listener() {
            private String lastStatus = "";

            @Override public void status(String status) {
                lastStatus = status;
                main.post(() -> {
                    if (!destroyed) report.setText(context + status);
                });
            }

            @Override public void spectrum(float[] bins, long centerHz) {
                if (latestSpectrum.getAndSet(new SpectrumFrame(bins, centerHz)) == null) {
                    main.post(() -> {
                        SpectrumFrame frame = latestSpectrum.getAndSet(null);
                        if (!destroyed && generation == token && frame != null)
                            spectrum.update(frame.bins(), frame.centerHz());
                    });
                }
            }

            @Override public void ended(String outcome, long[] counters) {
                String finalReport = context + outcome + "\n" + lastStatus
                    + "\nmetadata ABI1+gapSplit=" + Arrays.toString(counters);
                main.post(() -> {
                    session = null;
                    loadingFirmware = false;
                    previewRunning = false;
                    releaseFocus();
                    if (!destroyed) {
                        if (firmware) {
                            selected = null;
                            identity = null;
                        }
                        report.setText(previewStopReason.isEmpty() ? finalReport
                            : finalReport + "\n" + previewStopReason);
                        updateControls();
                        refresh();
                    }
                    releaseWhenClosed();
                });
            }
        });
        try {
            if (preview) session.enablePreview();
            if (rsp1b) session.startQualifiedRsp1b(config, seconds, firmware);
            else session.startQualifiedRsp1a(config, seconds, firmware);
        } catch (RuntimeException error) {
            session = null;
            loadingFirmware = false;
            previewRunning = false;
            releaseFocus();
            report.setText(context + error);
        }
        updateControls();
    }

    private void releaseWhenClosed() {
        if (destroyed && ownsLease && !collecting && session == null) {
            ownsLease = false;
            UsbIdentificationAccess.end();
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        if (report != null) state.putString("report", report.getText().toString());
        if (frequency != null) {
            state.putString("frequency", frequency.getText().toString());
            state.putString("lna", lna.getText().toString());
            state.putString("ifReduction", ifReduction.getText().toString());
        }
        super.onSaveInstanceState(state);
    }

    @Override protected void onStop() {
        stopPreview("FM preview left the foreground");
        super.onStop();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        ++generation;
        clearPermission();
        main.removeCallbacks(awaitReceiver);
        if (registered) unregisterReceiver(receiver);
        // Worker callbacks release the lease only after descriptor or native FD cleanup.
        if (session != null && !loadingFirmware) session.close();
        releaseWhenClosed();
        worker.shutdown();
        super.onDestroy();
    }
}
