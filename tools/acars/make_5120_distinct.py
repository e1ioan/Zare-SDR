#!/usr/bin/env python3
"""Supplemental MSK/AM fixtures with different licensed oracle payloads on every RF channel."""
from hashlib import sha256
from pathlib import Path
import subprocess

import numpy as np

ROOT = Path(__file__).resolve().parents[2]
RATE = 5_120_000


def make_fixtures(work, oracle):
    bodies = [
        bytes.fromhex(line.split()[2])
        for line in (ROOT / "core/src/test/resources/decoders/acars/oracle-expected.txt").read_text().splitlines()
    ][:5]
    assert len(set(bodies)) == 5
    audio = np.zeros((12000, 5), dtype=np.float64)
    for channel, body in enumerate(bodies):
        # ACARS uses odd byte parity and the reflected CCITT BCS, initialized to zero.
        data = bytes(b | (128 if b.bit_count() % 2 == 0 else 0) for b in body)
        crc = 0
        for byte in data:
            crc ^= byte
            for _ in range(8):
                crc = (crc >> 1) ^ (0x8408 if crc & 1 else 0)
        wire = bytes([1]) + data + bytes([crc & 255, crc >> 8, 127])
        physical = bytes([255]) * 20 + bytes([0xAB, 0x2A, 0x16, 0x16]) + wire
        previous = 1
        steps = []
        for byte in physical:
            for k in range(8):
                bit = (byte >> k) & 1
                steps.append(2 * np.pi if bit == previous else np.pi)
                previous = bit
        phase = np.concatenate(([0.0], np.cumsum(steps)))
        symbol = (np.arange(12000) / 12000 - (.12 + channel * .02)) * 2400
        at = np.floor(symbol).astype(int)
        valid = (at >= 0) & (at < len(steps))
        audio[valid, channel] = .5 * np.sin(phase[at[valid]] + np.asarray(steps)[at[valid]] * (symbol[valid] - at[valid]))

    # Validate the supplemental modulator and BCS independently before making RF.
    for start in (0, 4):
        samples = np.zeros((12000, 4), dtype="<f4")
        size = min(4, len(bodies) - start)
        samples[:, :size] = audio[:, start:start + size]
        path = work / f"distinct-oracle-{start}.f32"
        path.write_bytes(samples.tobytes())
        result = subprocess.check_output([str(oracle), str(path)], text=True)
        expected = sorted(f"{c} 0 {bodies[start + c].hex()}" for c in range(size))
        assert sorted(result.splitlines()) == expected, (result, expected)
        print("PASS independent distinct-payload oracle", result.strip(), flush=True)

    plans = [
        ("eu", 131625000, [131725000, 131525000, 131825000, 131850000]),
        ("na", 130875000, [131550000, 130025000, 130450000, 131125000, 131725000]),
    ]
    for name, center, channels in plans:
        path = work / f"distinct-{name}.cs16"
        with path.open("wb") as output:
            for first in range(0, RATE, 262144):
                n = np.arange(first, min(first + 262144, RATE))
                real = np.full(len(n), .1)
                imag = np.zeros(len(n))
                for c, hz in enumerate(channels):
                    modulation = np.interp(n * 12000.0 / RATE, np.arange(12000), audio[:, c])
                    envelope = .8 / len(channels) * (.5 + .35 * modulation / .5)
                    angle = 2 * np.pi * (hz - center) * n / RATE
                    real += envelope * np.cos(angle)
                    imag += envelope * np.sin(angle)
                iq = np.column_stack((real, imag))
                assert np.max(np.abs(iq)) < 1
                output.write(np.rint(iq * 32768).astype("<i2").tobytes())
        (work / f"distinct-{name}.tsv").write_text(
            "".join(f"{hz}\t{bodies[c].hex()}\n" for c, hz in enumerate(channels))
        )
        print(f"FIXTURE {name} 5120000 complex CS16_LE sha256={sha256(path.read_bytes()).hexdigest()}", flush=True)
