#!/usr/bin/env python3
"""
Spectrogram text (concurrent multi-tone, C/MT-Hellschreiber principle): reference generator.

Writes custom text as
  rf     complex I/Q SigMF archive, text visible in Zare's RF burst spectrogram
  audio  mono WAV for an FM/SSB voice transmitter, text visible in an audio spectrogram
  nfm    the audio, FM-modulated (2.5 kHz deviation) into a SigMF archive, text visible
         in an FM-audio (demodulated) spectrogram

usage:
  python3 spectro_text_ref.py rf    block  "Hello Zare 73" hello_rf      [--snr 6] [--center-hz 140250000]
  python3 spectro_text_ref.py rf    script "Hello Zare 73" hello_rf_s
  python3 spectro_text_ref.py audio script "Hello Zare 73" hello_audio
  python3 spectro_text_ref.py nfm   script "Hello Zare 73" hello_nfm     [--snr 30]
  add --preview to also write NAME_preview.png (simulated receiver view)

requires: numpy, scipy, pillow, matplotlib (preview);  script style: pip install Hershey-Fonts
fonts: block uses DejaVu Sans Mono Bold (any bold monospace TTF works)
"""
import argparse, io, json, tarfile, datetime, wave
import numpy as np
from PIL import Image, ImageDraw, ImageFont

# ---- presets (identical to the Kotlin PaintSpec presets) -------------------------------
#            column ms, row Hz, centre Hz, edge ramp ms, rows
PRESETS = {
    ("rf", "block"):     (2.0, 1000.0, 0.0, .5, 10),
    ("rf", "script"):    (1.6,  700.0, 0.0, .5, 22),
    ("audio", "block"):  (12.0, 200.0, 1500.0, 5.0, 10),
    ("audio", "script"): (10.0, 115.0, 1500.0, 5.0, 20),
}
MAX_COLUMNS = {"rf": {"block": 76, "script": 96}, "audio": {"block": 106, "script": 125}}
SNR_BW = 20_000.0          # SNR = average burst power / noise power in 20 kHz

# ---- text -> bitmap (row 0 = top = highest frequency, values 0..1) -----------------------
def block_bitmap(text, rows=10):
    font_px = 12 * rows // 10
    font = ImageFont.truetype("DejaVuSansMono-Bold.ttf", font_px)
    w = int(font.getlength(text)) + 4
    img = Image.new("L", (w, rows + 8), 0)
    ImageDraw.Draw(img).text((2, 0), text, fill=255, font=font)
    a = np.asarray(img, float) / 255
    lit = np.flatnonzero(a.max(1) > .5)
    a = a[lit[0]: lit[0] + rows]                     # fixed height from the first lit row
    return (a > .45).astype(float)

def script_bitmap(text, rows=16):
    """Hershey 'scripts': public-domain single-stroke cursive, drawn thick at 8x, downsampled."""
    from HersheyFonts import HersheyFonts
    h = HersheyFonts(); h.load_default_font("scripts"); h.normalize_rendering(100)
    segs = list(h.lines_for_text(text))
    pts = np.array([p for s in segs for p in s], float)
    x0 = pts[:, 0].min()
    y0, y1 = pts[:, 1].min(), pts[:, 1].max()       # fit the text's own height: cursive needs
                                                     # every row it can get to stay readable
    S = 8
    scale = (rows - 1) * S / (y1 - y0)
    W = int((pts[:, 0].max() - x0) * scale) + 4 * S
    H = rows * S
    img = Image.new("L", (W, H), 0); d = ImageDraw.Draw(img)
    for (ax, ay), (bx, by) in segs:
        d.line([((ax - x0) * scale + 2 * S, H - S / 2 - (ay - y0) * scale),
                ((bx - x0) * scale + 2 * S, H - S / 2 - (by - y0) * scale)],
               fill=255, width=int(1.0 * S))
    a = np.asarray(img.resize((W // S, rows), Image.LANCZOS), float) / 255
    return np.clip(a * 1.4, 0, 1)

def split(bmp, max_cols):
    """Cut a long line at blank columns (widest gap in the second half of each window)."""
    blank = bmp.max(0) < .05
    out, start, W = [], 0, bmp.shape[1]
    while start < W:
        while start < W and blank[start]: start += 1
        if start >= W: break
        end = min(W, start + max_cols)
        if end < W:
            best, cut, run = 0, -1, 0
            for c in range(start + max_cols // 2, end):
                run = run + 1 if blank[c] else 0
                if run and run >= best: best, cut = run, c - run + 1
            if cut > start: end = cut
        last = end
        while last > start and blank[last - 1]: last -= 1
        out.append(bmp[:, start:last]); start = end
    return out

# ---- bitmap -> signal ------------------------------------------------------------------
def _amplitudes(bmp, col_ms, fs):
    """Per-row pixel amplitude per sample; one blank column of fade on each side."""
    H, W = bmp.shape
    n = int(round((W + 2) * col_ms * fs / 1000))
    x = np.arange(n) * 1000.0 / fs / col_ms - 1.5
    padded = np.pad(bmp, ((0, 0), (1, 1)))            # virtual blank columns -1 and W
    return n, [np.interp(x + 1, np.arange(W + 2), padded[r]) for r in range(H)]

def paint_iq(bmp, col_ms, row_hz, center_hz, ramp_ms, fs, seed=3):
    H, W = bmp.shape
    n, amps = _amplitudes(bmp, col_ms, fs)
    t = np.arange(n) / fs
    rng = np.random.default_rng(seed); out = np.zeros(n, complex)
    for r in range(H):
        ph = rng.uniform(0, 2 * np.pi)
        if bmp[r].max() < .05: continue
        f = center_hz + ((H - 1) / 2 - r) * row_hz
        out += amps[r] * np.exp(1j * (2 * np.pi * f * t + ph))
    return _ramp(out, ramp_ms, fs)

def paint_audio(bmp, col_ms, row_hz, center_hz, ramp_ms, fs, seed=5):
    H, W = bmp.shape
    n, amps = _amplitudes(bmp, col_ms, fs)
    t = np.arange(n) / fs
    rng = np.random.default_rng(seed); out = np.zeros(n)
    for r in range(H):
        ph = rng.uniform(0, 2 * np.pi)
        if bmp[r].max() < .05: continue
        f = center_hz + ((H - 1) / 2 - r) * row_hz
        out += amps[r] * np.sin(2 * np.pi * f * t + ph)
    return _ramp(out, ramp_ms, fs)

def _ramp(x, ramp_ms, fs):
    k = min(len(x) // 2, int(round(ramp_ms * fs / 1000)))
    if k:
        g = .5 - .5 * np.cos(np.pi * np.arange(k) / k)
        x[:k] *= g; x[-k:] *= g[::-1]
    return x

def fm_modulate(audio, audio_fs, iq_fs, deviation_hz=2500.0):
    from scipy.signal import resample_poly
    from math import gcd
    g = gcd(iq_fs, audio_fs)
    a = resample_poly(audio, iq_fs // g, audio_fs // g)
    a = a / max(1e-12, np.max(np.abs(a)))
    return np.exp(1j * 2 * np.pi * deviation_hz * np.cumsum(a) / iq_fs)

# ---- files -----------------------------------------------------------------------------
def write_sigmf(name, bursts, fs, center_hz, period_ms, seconds, snr_db, description):
    period = int(round(period_ms * fs / 1000)); total = int(seconds * fs)
    assert all(len(b) <= period for b in bursts), "burst longer than period"
    p_burst = np.mean(np.concatenate([np.abs(b) ** 2 for b in bursts]))
    noise = p_burst * (1e-5 if snr_db is None else 10 ** (-snr_db / 10) * fs / SNR_BW)
    x = np.zeros(total, complex)
    for i, s in enumerate(range(0, total, period)):
        b = bursts[i % len(bursts)][: total - s]; x[s: s + len(b)] = b
    rng = np.random.default_rng(11)
    x += np.sqrt(noise / 2) * (rng.standard_normal(total) + 1j * rng.standard_normal(total))
    x *= .9 / (max(np.abs(b).max() for b in bursts) + 4 * np.sqrt(noise))
    il = np.empty(2 * total); il[0::2] = x.real; il[1::2] = x.imag
    data = np.clip(np.round(il * 127.5 + 127.5), 0, 255).astype(np.uint8)
    meta = {"global": {"core:datatype": "cu8", "core:sample_rate": fs, "core:version": "1.0.0",
                       "core:description": description, "core:hw": "Synthetic spectrogram text",
                       "core:recorder": "spectro_text_ref.py"},
            "captures": [{"core:sample_start": 0, "core:frequency": center_hz,
                          "core:datetime": datetime.datetime.now(datetime.timezone.utc)
                          .strftime("%Y-%m-%dT%H:%M:%SZ")}],
            "annotations": []}
    with tarfile.open(name + ".sigmf", "w", format=tarfile.PAX_FORMAT) as tar:
        for fn, blob in ((f"{name}/{name}.sigmf-meta", json.dumps(meta, indent=2).encode()),
                         (f"{name}/{name}.sigmf-data", data.tobytes())):
            ti = tarfile.TarInfo(fn); ti.size = len(blob); ti.mode = 0o644
            ti.mtime = int(datetime.datetime.now().timestamp()); tar.addfile(ti, io.BytesIO(blob))
    return x

def write_wav(path, bursts, fs, gap_ms=800, repeats=3):
    gap = np.zeros(int(gap_ms * fs / 1000))
    y = np.concatenate([gap] + [np.concatenate([b, gap]) for _ in range(repeats) for b in bursts])
    y = y / np.max(np.abs(y)) * 10 ** (-3 / 20)
    with wave.open(path, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(fs)
        w.writeframes(np.round(y * 32767).astype("<i2").tobytes())
    return y

# ---- receiver simulations for the preview ------------------------------------------------
def _spec(x, n, hop):
    w = np.hanning(n)
    S = np.array([np.abs(np.fft.fft(x[i:i + n] * w)) ** 2 for i in range(0, len(x) - n, hop)]).T
    S = 10 * np.log10(S + 1e-12); return S - S.max()

def preview_rf(x, fs, seconds, path, half_khz=7.5):
    """Zare burst spectrogram: 64 kS/s, 128-pt Hann, 50% overlap, -60..0 dB, +-half_khz."""
    from scipy.signal import resample_poly
    y = resample_poly(x[: int(seconds * fs)], 1, fs // 64000)
    S = np.fft.fftshift(_spec(y, 128, 64), axes=0)
    k = int(half_khz * 1000 / 500)
    _show(S[64 - k: 64 + k + 1], [0, seconds * 1000, -half_khz, half_khz], "ms", "kHz", path)

def preview_audio(a, fs, seconds, path):
    """Audio spectrogram: 16 ms Hann, 50% overlap, 0..3.2 kHz."""
    n = int(.016 * fs) // 2 * 2
    S = _spec(a[: int(seconds * fs)], n, n // 2)[: int(3200 / (fs / n))]
    _show(S, [0, seconds, 0, 3.2], "s", "kHz", path)

def _show(S, extent, xl, yl, path):
    import matplotlib; matplotlib.use("Agg"); import matplotlib.pyplot as plt
    plt.figure(figsize=(11, 2.6))
    plt.imshow(np.clip((S + 60) / 60, 0, 1), origin="lower", aspect="auto", cmap="turbo", extent=extent)
    plt.xlabel(xl); plt.ylabel(yl); plt.tight_layout(); plt.savefig(path, dpi=100); plt.close()

# ---- CLI -------------------------------------------------------------------------------
if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("target", choices=["rf", "audio", "nfm"])
    ap.add_argument("style", choices=["block", "script"])
    ap.add_argument("text"); ap.add_argument("name")
    ap.add_argument("--snr", type=float)
    ap.add_argument("--center-hz", type=int, default=None)
    ap.add_argument("--seconds", type=float, default=15)
    ap.add_argument("--preview", action="store_true")
    a = ap.parse_args()

    kind = "rf" if a.target == "rf" else "audio"
    col_ms, row_hz, center, ramp_ms, rows = PRESETS[(kind, a.style)]
    bmp = block_bitmap(a.text, rows) if a.style == "block" else script_bitmap(a.text, rows)
    pieces = split(bmp, MAX_COLUMNS[kind][a.style])

    if a.target == "rf":
        fs = 1_024_000
        bursts = [paint_iq(p, col_ms, row_hz, center, ramp_ms, fs) for p in pieces]
        cf = a.center_hz or 140_250_000
        desc = (f"Spectrogram text (RF, {a.style}): {a.text!r}, {len(bursts)} burst(s), one every 400 ms. "
                f"View: Signal ID burst spectrogram, one burst selected (<160 ms), target width >= 18 kHz.")
        x = write_sigmf(a.name, bursts, fs, cf, 400.0, a.seconds, a.snr, desc)
        if a.preview: preview_rf(x, fs, .17, a.name + "_preview.png")
    else:
        afs = 48_000
        bursts = [paint_audio(p, col_ms, row_hz, center, ramp_ms, afs) for p in pieces]
        if a.target == "audio":
            y = write_wav(a.name + ".wav", bursts, afs)
            if a.preview: preview_audio(y, afs, min(len(y) / afs, 4.0), a.name + "_preview.png")
        else:
            fs = 1_024_000
            # One continuous transmission (carrier always on, like a held PTT):
            # the text repeats with 0.4 s of silent audio between copies.
            gap = np.zeros(int(.4 * afs))
            one = np.concatenate([np.concatenate([b, gap]) for b in bursts])
            reps = int(np.ceil(a.seconds * afs / len(one)))
            iq = fm_modulate(np.tile(one, reps)[: int(a.seconds * afs)], afs, fs, 2500.0)
            cf = a.center_hz or 446_180_000
            desc = (f"NFM (2.5 kHz deviation) carrying spectrogram text in its audio: {a.text!r}. "
                    f"Invisible in the RF view; read it in an FM-audio spectrogram (16 ms FFT).")
            x = write_sigmf(a.name, [iq[: int(a.seconds * fs)]], fs, cf, a.seconds * 1000, a.seconds,
                            30.0 if a.snr is None else a.snr, desc)
            if a.preview:
                from scipy.signal import resample_poly
                y = resample_poly(x[: 4 * fs], 1, 16)
                f = np.angle(y[1:] * np.conj(y[:-1])) * 64000 / (2 * np.pi)
                preview_audio(f, 64000, 4.0, a.name + "_preview.png")
    print(a.name, f"{len(pieces)} piece(s), columns {[p.shape[1] for p in pieces]}, rows {bmp.shape[0]}")
