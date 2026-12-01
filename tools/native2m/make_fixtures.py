#!/usr/bin/env python3
"""Remodulate the checked-in AIS and RS41 2.048 MS/s oracle waveforms to CS16 at 2 MS/s."""

import argparse
from hashlib import sha256
from pathlib import Path

import numpy as np
from scipy.signal import resample_poly


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2] / "core/src/test/resources/decoders"
    args.output.mkdir(parents=True, exist_ok=True)
    for decoder, name in (("ais", "dual"), ("rs41", "clean")):
        data = (root / decoder / f"{name}-2048000.cu8").read_bytes()
        samples = (np.frombuffer(data, dtype=np.uint8).reshape(-1, 2).astype(np.float64) - 127.5) / 127.5
        # scipy aligns sample zero and removes the conversion filter's group delay.
        native = resample_poly(samples, 125, 128, axis=0)
        result = np.clip(np.rint(native * 32768), -32768, 32767).astype("<i2").tobytes()
        (args.output / f"{decoder}.cs16").write_bytes(result)
        print(f"{decoder}: {len(result) // 4} complex at 2000000, SHA-256 {sha256(result).hexdigest()}")


if __name__ == "__main__":
    main()
