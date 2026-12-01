#!/usr/bin/env python3
"""Run externally encoded YSF frames through the shared-format host pool consumer."""
import argparse
import math
import re
import subprocess
from pathlib import Path

import numpy as np
from scipy.signal import upfirdn, resample_poly


def waveform(frames, phase, ppm=0):
    stream = np.unpackbits(np.frombuffer(b"".join(frames), np.uint8)).reshape(-1, 2)
    d = stream @ np.array([2, 1])
    levels = np.array([1.0, 3.0, -1.0, -3.0])[d]
    # Independent transmit RRC via sampled frequency response and IFFT. At 4800
    # baud, flat to 1920 Hz and zero above 2880 Hz (Yaesu 1.02 section 3.2).
    freq = np.abs(np.fft.fftfreq(2048, 1 / 48000))
    response = np.ones(2048)
    roll = (freq > 1920) & (freq < 2880)
    response[freq >= 2880] = 0
    response[roll] = np.cos(np.pi * (freq[roll] - 1920) / 1920)
    pulse = np.fft.fftshift(np.fft.ifft(response).real)[1024 - 80 : 1024 + 81] * 10
    # A short alternating lead-in permits RF filter settling before the first sync.
    symbols = np.r_[np.tile([3.0, -3.0], 20), levels, np.zeros(145)]
    disc = upfirdn(pulse, symbols, up=10)
    t = np.arange(len(disc)) * (1 + ppm * 1e-6) - phase
    return np.interp(t, np.arange(len(disc)), disc, left=0, right=0)


def iq(disc, rate, offset, deviation=900, noise=0, drift=0, seed=229):
    t = np.arange(len(disc)) / 48000
    z = (
        0.65 * np.exp(2j * np.pi * np.cumsum(disc * deviation + drift * t) / 48000)
    ).astype(np.complex64)
    g = math.gcd(48000, rate)
    z = resample_poly(z, rate // g, 48000 // g)
    if offset:
        z *= np.exp(2j * np.pi * offset / rate * np.arange(len(z))).astype(np.complex64)
    if noise:
        rng = np.random.default_rng(seed)
        z += noise * (
            rng.standard_normal(len(z), dtype="f")
            + 1j * rng.standard_normal(len(z), dtype="f")
        )
    return z


def encode(z, fmt):
    z = z.astype(np.complex64).view(np.float32)
    if fmt == "cf32":
        return z.astype("<f4").tobytes()
    if fmt == "cu8":
        return np.rint(np.clip(z * 127.5 + 127.5, 0, 255)).astype("u1").tobytes()
    return np.rint(np.clip(z * 32768, -32768, 32767)).astype("<i2").tobytes()


def decode(host, z, rate, offset, fmt):
    text = subprocess.check_output(
        [str(host), str(rate), str(offset), fmt], input=encode(z, fmt)
    ).decode()
    return [s.split() for s in text.splitlines()]


def main():
    p = argparse.ArgumentParser()
    p.add_argument("fixtures", type=Path)
    p.add_argument("host", type=Path)
    p.add_argument("--quick", action="store_true")
    a = p.parse_args()
    raw = (a.fixtures / "frames.bin").read_bytes()
    frames = [raw[i : i + 120] for i in range(0, len(raw), 120)]
    req = (a.fixtures / "requests.bin").read_bytes()
    r = [req[i : i + 134] for i in range(0, len(req), 134)]

    def expected(i):
        q = r[i]
        fi = q[0] >> 6
        dt = q[2] & 3
        fn = (q[1] >> 3) & 7
        ft = q[1] & 7
        a, b = q[4:24], q[24:44]
        if fi == 1:
            if dt == 0:
                b = None
            if dt == 2:
                a, b = a[:10], None
            if dt == 3:
                a, b = (a if fn == 0 and ft == 1 else None), None
        return [
            q[:4].hex(),
            a.hex() if a else "-",
            b.hex() if b else "-",
            frames[i][30:].hex(),
        ]

    cases = 0
    recovered = 0
    rates = [
        int(v)
        for v in re.findall(
            r"SDR_INPUT_RATE\((\d+)",
            (
                Path(__file__).resolve().parents[2] / "native/common/input_rates.def"
            ).read_text(),
        )
    ]
    for k, rate in enumerate(rates[:1] if a.quick else rates):
        indexes = [0, 1, 5, 15, 16, 22, 23]
        for j, fmt in enumerate(["cu8", "cs16", "cf32"]):
            offset = [0, 37123, -43475][(k + j) % 3]
            deviation = [900, -450, 450, -900][(k + j) % 4]
            z = iq(
                waveform([frames[i] for i in indexes], (k + j) % 10),
                rate,
                offset,
                deviation,
            )
            rows = decode(a.host, z, rate, offset, fmt)
            valid = [x for x in rows if x[0] == "1"]
            assert [x[3:] for x in valid] == [expected(i) for i in indexes], (
                rate,
                fmt,
                offset,
                [(x[:6]) for x in rows],
            )
            times = [int(x[1]) + int(x[2]) / 96000 for x in valid]
            assert all(
                abs((t - times[0]) - i * rate / 10) <= rate / 4800
                for i, t in enumerate(times)
            )
            assert abs(times[0] - 480 * rate / 48000) < rate / 4800, (rate, times[0])
            cases += 1
            recovered += len(valid)
    print(
        f"Clean: {cases} rate/format combinations, {recovered}/{cases*7} frames; exact FICH/DCH/payload and source timing"
    )
    rate = 250000
    for deviation, ppm, noise, drift in [(900, 70, 0.07, 90), (-450, -55, 0.06, -80)]:
        z = iq(waveform(frames, 3.6, ppm), rate, 17000, deviation, noise, drift)
        rows = decode(a.host, z, rate, 17000, "cu8")
        good = [x for x in rows if x[0] == "1"]
        # Frame payload includes uncoded speech bits, which may change under impairment.
        correct = sum(x[3:6] == expected(i)[:3] for i, x in enumerate(good))
        print(
            f"Seed 229, deviation {deviation} Hz, clock {ppm} ppm, AWGN sigma {noise} per IQ component, drift {drift} Hz/s: {correct}/{len(frames)} FICH and data exact"
        )
        assert correct == len(frames)
    # Hardware-center DC lies inside this offset channel. Inject it before
    # the receiver mixer and check all 90 payload bytes, including speech.
    indexes = [0, 5, 6, 7, 8, 13]
    for offset in (-1477, 0, 1477):
        z = iq(waveform([frames[i] for i in indexes], 2), rate, offset)
        # Receiver running for 150 ms before the transmitter keys up.
        biased = np.r_[np.zeros(round(rate * 0.15)), 0.55 * z] + (0.12 + 0.32j)
        rows = decode(a.host, biased, rate, offset, "cs16")
        assert [x[3:] for x in rows if x[0] == "1"] == [expected(i) for i in indexes]
    print("Hardware-center DC: all 18 FICH, data and speech payloads exact")

    damaged = [bytearray(x) for x in [frames[0], frames[0], frames[0], frames[0]]]
    damaged[0][7] ^= 0x23
    damaged[1][5:30] = bytes(25)
    for j in range(5):
        damaged[2][30 + j * 18 : 39 + j * 18] = bytes(9)
    for j in range(30, 120):
        damaged[3][j] = 0
    rows = decode(a.host, iq(waveform(damaged, 2), rate, 0), rate, 0, "cs16")
    assert [x[0] for x in rows][:4] == ["1", "2", "1", "1"], [
        (r[0], r[3:6]) for r in rows
    ]
    assert (
        rows[0][3:6] == expected(0)[:3]
        and rows[2][4:6] == ["-", expected(0)[2]]
        and rows[3][4:6] == ["-", "-"]
    )
    print(
        "Damaged: corrected FICH, rejected FICH, one/both rejected DCHs; surviving channel exact"
    )


if __name__ == "__main__":
    main()
