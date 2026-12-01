#!/usr/bin/env python3
"""Decode the synthetic complex transmitter through DSDcc's own symbol timing and slicer."""
import argparse
import subprocess
import tempfile
from collections import Counter
from pathlib import Path

import numpy as np
from scipy.signal import resample_poly
from matrix import iq, waveform

p = argparse.ArgumentParser()
p.add_argument("fixtures", type=Path)
p.add_argument("reference", type=Path)
p.add_argument("gateway", type=Path)
args = p.parse_args()
raw = (args.fixtures / "frames.bin").read_bytes()
frames = [raw[i : i + 120] for i in range(0, len(raw), 120)]
with tempfile.TemporaryDirectory() as tmp:
    work = Path(tmp)
    for delta in [900, -450]:
        # Include three repeated sequences to allow an independent receiver to acquire at any frame.
        target = 37000
        rate = 250000
        z = iq(waveform(frames * 3, 0), rate, target, delta)
        centered = z * np.exp(-2j * np.pi * target * np.arange(len(z)) / rate)
        base = resample_poly(centered, 24, 125)
        discriminator = np.angle(base[1:] * np.conj(base[:-1])) * 48000 / (2 * np.pi)
        # Set the known discriminator polarity and level at DSDcc's 16-bit audio port.
        audio = np.rint(np.clip(discriminator * 4500 / delta, -32768, 32767)).astype(
            "<i2"
        )
        ref = work / "raw.bin"
        subprocess.run(
            [args.reference, "capture", ref],
            input=audio.tobytes(),
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        data = ref.read_bytes()
        counts = Counter(data[i : i + 120] for i in range(0, len(data), 120))
        verified = sum(all_counts > 0 for all_counts in (counts[f] for f in frames))
        exact = sum((Counter(frames * 3) & counts).values())
        print(
            f"{delta:+} Hz per level, +37 kHz channel: DSDcc recovered {exact}/72 exact frame bytes; {verified}/24 fixture rows represented"
        )

        def blocks(source):
            return (
                subprocess.check_output([args.gateway, "blocks"], input=source)
                .decode()
                .splitlines()
            )

        expected = blocks(raw)
        received = blocks(data)
        src = np.frombuffer(raw, np.uint8).reshape(-1, 120)
        dst = np.frombuffer(data, np.uint8).reshape(-1, 120)
        pop = np.array([v.bit_count() for v in range(256)])
        distance = pop[dst[:, None, :] ^ src[None, :, :]].sum(axis=2)
        aligned = distance.argmin(axis=1).tolist()
        verified_rows = set()
        for n, index in enumerate(aligned):
            if distance[n, index] < 32 and received[n] == expected[index]:
                verified_rows.add(index)
        print(
            f"{len(verified_rows)}/24 distinct input rows independently recovered after FICH/DCH correction"
        )
        assert exact >= len(frames) * 2 and len(verified_rows) == len(frames)
