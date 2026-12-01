#!/usr/bin/env python3
"""Cross-check a complete upstream FLEX message, then replay its real encoded bits at network cadence."""
import argparse
import subprocess
from pathlib import Path

import numpy as np
from catalog_fixtures import Corpus, CENTER, OFFSET


def main():
    p = argparse.ArgumentParser(description=__doc__)
    for name in ["out", "source", "tools"]:
        p.add_argument(name, type=Path)
    a = p.parse_args()
    pin = subprocess.check_output(
        ["git", "-C", a.source, "rev-parse", "HEAD"], text=True
    ).strip()
    assert pin == "10c0aeb68bc78a58b7019a45ab4e1bfee4fc9592"
    c = Corpus(a.out)
    raw = c.root / "message.raw"
    subprocess.run(
        [a.tools / "gen-ng", "-t", "raw", "-f", "ZARE FLEX", raw], check=True
    )
    decoded = subprocess.check_output(
        [a.tools / "multimon-ng", "-q", "-a", "FLEX_NEXT", "-t", "raw", raw], text=True
    )
    assert "1600/2" in decoded and "ZARE FLEX" in decoded, decoded
    print(decoded.strip())
    # gen-ng supplies standalone acquisition/trailing padding. Retain its complete on-air
    # Sync1, FIW, Sync2 and 11 data blocks; use the 32 dotting bits of a network frame.
    inc = 0x10000 * 1600 // 22050
    pcm = np.fromfile(raw, dtype="<i2")
    centers = np.floor((np.arange(3992) + 0.5) * 65536 / inc).astype(int) - 1
    tx = (pcm[centers] > 0).astype("u1")
    payload = tx[960 : 960 + 64 + 16 + 32 + 40 + 2816]
    for case in ["verified", "damaged-fiw", "wrong-cadence"]:
        unit = np.r_[np.tile([0, 1], 16), payload].astype("u1")
        assert len(unit) == 3000
        if case == "damaged-fiw":
            unit[32 + 64 + 16 + 9] ^= 1
        if case == "wrong-cadence":
            unit = np.r_[unit, np.zeros(16, dtype="u1")]
        bits = np.r_[np.tile([0, 1], 160), np.tile(unit, 3)]
        freq = (2 * bits.astype(float) - 1) * 4250
        z = 0.38 * np.exp(2j * np.pi * np.cumsum(np.repeat(freq, 40)) / 64000)
        path = c.iq("flex-multimon-" + case, z, 64000)
        verdict = "FLEX 1600/2" if case == "verified" else None
        c.window(
            "flex-multimon-" + case,
            path,
            1024000,
            CENTER,
            CENTER + OFFSET,
            15000,
            verdict,
        )
        if verdict:
            c.window(
                "flex-multimon-late",
                path,
                1024000,
                CENTER,
                CENTER + OFFSET,
                15000,
                verdict,
                start=0.45,
            )
    c.finish()


if __name__ == "__main__":
    main()
