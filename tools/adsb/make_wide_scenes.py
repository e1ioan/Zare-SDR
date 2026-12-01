#!/usr/bin/env python3
"""Generate 5.120 MS/s, signed-complex Mode S from known PPM intervals in source time.
Also run the pinned dump1090 test oracle on the very same signed IQ via SciPy -> 2 MHz.
No recordings or generated IQ belong in the handoff.
"""
from pathlib import Path
import hashlib
import subprocess
import sys
import tarfile

import numpy as np
from scipy.signal import resample_poly

HERE = Path(__file__).resolve().parent
VECTORS = (HERE.parents[1] / "core/src/test/resources/decoders/adsb/published.hex").read_text().splitlines()
RATE = 5_120_000
SAMPLES_PER_US = RATE / 1e6
SEED = 0x1090


def add_pulses(iq, preamble, message, amplitude, offset_hz):
    half_cells = [0, 2, 7, 9]
    for i, bit in enumerate(np.unpackbits(np.frombuffer(bytes.fromhex(message), dtype=np.uint8))):
        half_cells.append(16 + 2 * i + int(bit == 0))
    for cell in half_cells:
        left = preamble + cell * SAMPLES_PER_US / 2
        right = left + SAMPLES_PER_US / 2
        n = np.arange(int(left), int(np.ceil(right)))
        aperture = np.maximum(0, np.minimum(n + 1, right) - np.maximum(n, left))
        iq[n] += amplitude * aperture * np.exp(1j * (0.71 + 2 * np.pi * offset_hz * n / RATE))


def scene(directory, name, levels, noise, oracle, *, invalid=False, short=False):
    words = VECTORS
    if short:
        # Unoverlaid Mode S parity, generator polynomial 0x1fff409.
        value = int("584840D6000000", 16)
        dividend = value
        for i in range(55, 23, -1):
            if dividend & (1 << i):
                dividend ^= 0x1fff409 << (i - 24)
        words = [f"{value | dividend:014X}"]
    starts = [1000.0, 3031.25, 5062.5, 7093.75, 9124.125][:len(words)]
    size = int(np.ceil(starts[-1] + (8 + len(words[-1]) * 4) * SAMPLES_PER_US))
    if len(words) > 1:
        size += 1400
    rng = np.random.default_rng(SEED)
    iq = noise * (rng.normal(size=size) + 1j * rng.normal(size=size))
    truth = []
    for i, (start, frame, amplitude) in enumerate(zip(starts, words, levels)):
        add_pulses(iq, start, frame, amplitude, [0, 15_000, -40_000, 75_000, -65_000][i])
        truth.append((frame, int(np.floor(start)), int(np.ceil(start + (8 + len(frame)*4) * SAMPLES_PER_US))-1))
    if invalid:
        corrupted = words[0][:12] + "C2" + words[0][14:]
        assert corrupted != words[0]
        add_pulses(iq, 10400.25, corrupted, 0.4, 2000)
    samples = np.column_stack((iq.real, iq.imag))
    signed = np.clip(np.rint(samples * 32768), -32768, 32767).astype("<i2")
    signed.tofile(directory / (name + ".cs16"))
    (directory / (name + ".tsv")).write_text("".join(f"{w}\t{a}\t{b}\n" for w,a,b in truth))
    reference = resample_poly(signed.astype(float), 25, 64, axis=0, window=("kaiser", 8.0))
    # The test oracle only accepts unsigned bytes. One linear full-scale gain per
    # scene makes its quantizer usable for the weak signed-16 scenes.
    gain = 118 / max(1, np.max(np.abs(reference)))
    raw = np.clip(np.rint(reference * gain + 127.5), 0, 255).astype(np.uint8)
    raw.tofile(directory / "oracle.cu8")
    answer = subprocess.check_output([oracle, directory / "oracle.cu8"], text=True)
    frames = [x.strip("*;").upper() for x in answer.splitlines()]
    (directory / (name + ".oracle")).write_text("".join(f + "\n" for f in frames))
    print(name, "sha256", hashlib.sha256(signed.tobytes()).hexdigest(), "samples", size,
          "injected", len(truth), "dump1090", frames, flush=True)


def main(directory):
    directory.mkdir(parents=True, exist_ok=True)
    with tarfile.open(HERE / "vendor/dump1090-efe64db.tar.gz") as archive:
        archive.extractall(directory, filter="data")
    upstream = next(directory.glob("dump1090-*/dump1090.c")).parent
    oracle = directory / "oracle"
    subprocess.run(["cc", "-O2", "-ffunction-sections", "-fdata-sections", "-I", HERE,
                    "-I", upstream, HERE / "oracle.c", "-Wl,--gc-sections", "-lm", "-lpthread",
                    "-o", oracle], check=True)
    scene(directory, "clean", [.52, .25, .1, .06, .035], .00018, oracle, invalid=True)
    scene(directory, "weak", [.018]*5, .003, oracle)
    scene(directory, "weak-limit", [.005]*5, .0035, oracle)
    scene(directory, "noise", [], .006, oracle)
    scene(directory, "short-end", [.32], 0, oracle, short=True)


if __name__ == "__main__":
    main(Path(sys.argv[1]).resolve())
