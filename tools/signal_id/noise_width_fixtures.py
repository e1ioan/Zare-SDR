#!/usr/bin/env python3
"""Deterministic width sweep for the production pool/Signal ID host reader.

No captures or speech are needed. The tone has smooth keyed edges and is well
inside all tested passbands, with independent complex Gaussian source noise.
"""
import argparse
import json
from pathlib import Path

import numpy as np

WIDTHS = (2500, 6000, 11999, 12000, 15000, 25000, 35000, 40000)


def generate(out):
    out = out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    rate = 1024000
    center = 434550000
    target = center - 75000
    rng = np.random.default_rng(38219)
    seconds = 2
    n = rate * seconds
    t = np.arange(n) / rate
    noise = .04 * (rng.standard_normal(n) + 1j * rng.standard_normal(n))
    gate = np.zeros(n)
    for first in (.3, .85, 1.4):
        x = t - first
        edge = .002
        g = np.clip(x / edge, 0, 1) * np.clip((.06 - x) / edge, 0, 1)
        gate += g
    tone = .06 * gate * np.exp(2j * np.pi * (target - center + 300) * t)
    rows = []
    for name, signal in (("noise", noise), ("bursts", tone + noise)):
        file = out / (name + ".cf32")
        signal.astype("<c8").tofile(file)
        for width in WIDTHS:
            rows.append(dict(name=f"{name}-{width}", file=str(file), dataOffset=0,
                             width=8, rate=rate, center=center, target=target,
                             bandwidth=rate, start=0, samples=n, selectedWidth=width))
    (out / "manifest.json").write_text(json.dumps(rows, indent=2))


def verify(results):
    rows = [json.loads(line) for line in results.read_text().splitlines()]
    assert len(rows) == 2 * len(WIDTHS)
    for row in rows:
        c = row["card"]
        assert not row["error"] and c and c["drops"] == 0 and not c["proofs"], row["window"]
        f = c["features"]
        if row["window"].startswith("noise-"):
            assert f["count"] == 0, (row["window"], f["count"])
        else:
            assert f["count"] == 3, (row["window"], f["count"])
            assert abs(f["widthMs"] - 60) <= 5, (row["window"], f["widthMs"])
    print(f"PASS {len(rows)} production replay width cases, zero false protocol proofs or drops")


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("out", type=Path, nargs="?")
    p.add_argument("--verify", type=Path)
    a = p.parse_args()
    if a.verify:
        verify(a.verify)
    elif a.out:
        generate(a.out)
    else:
        p.error("supply output directory or --verify results.jsonl")
