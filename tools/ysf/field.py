#!/usr/bin/env python3
"""Compare a local DSDcc discriminator capture and independent reference frames."""
import argparse
import hashlib
import subprocess
import tempfile
from pathlib import Path

import numpy as np
from matrix import decode, iq

p = argparse.ArgumentParser()
for arg in ("capture", "reference", "gateway", "host"):
    p.add_argument(arg, type=Path)
args = p.parse_args()
source = args.capture.read_bytes()
assert (
    hashlib.sha256(source).hexdigest()
    == "a9d12d1ff8c1b35cac32ba9e6f66c3a8d23cfee275fb6d4b60879d5333134ccd"
)
with tempfile.TemporaryDirectory() as work:
    packed = Path(work) / "sliced.bin"
    subprocess.run(
        [args.reference, "capture", packed],
        input=source,
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    reference = packed.read_bytes()
raw_frames = np.frombuffer(reference, np.uint8).reshape(-1, 120)
blocks = (
    subprocess.check_output([args.gateway, "blocks"], input=reference)
    .decode()
    .splitlines()
)
disc = np.frombuffer(source, "<i2").astype("f8")
z = iq(disc, 250000, 0, deviation=0.13)
ours = [row for row in decode(args.host, z, 250000, 0, "cs16") if row[0] == "1"]
payloads = np.array([list(bytes.fromhex(row[-1])) for row in ours], dtype=np.uint8)
pop = np.array([i.bit_count() for i in range(256)], dtype=np.uint8)
dist = pop[np.bitwise_xor(payloads[:, None, :], raw_frames[None, :, 30:])].sum(axis=2)
# Global sequence alignment. A skipped detection has cost 55 raw bit errors;
# only align two receptions when cheaper than dropping both (110 of 720 bits).
n, m = dist.shape
cost = np.zeros((n + 1, m + 1), dtype=int)
cost[:, 0] = np.arange(n + 1) * 55
cost[0, :] = np.arange(m + 1) * 55
step = np.zeros((n + 1, m + 1), dtype=np.uint8)
for i in range(1, n + 1):
    for j in range(1, m + 1):
        paths = (
            cost[i - 1, j - 1] + int(dist[i - 1, j - 1]),
            cost[i - 1, j] + 55,
            cost[i, j - 1] + 55,
        )
        k = paths.index(min(paths))
        cost[i, j] = paths[k]
        step[i, j] = k
i, j = n, m
pairs = []
while i and j:
    k = step[i, j]
    if k == 0:
        pairs.append((i - 1, j - 1))
    i -= k != 2
    j -= k != 1
fich_good = blocks_good = both = 0
for i, j in pairs:
    ref = blocks[j].split()
    if ref and ref[0] != "-":
        fich_good += ref[0] == ours[i][3]
        for a, b in zip(ref[1:], ours[i][4:6]):
            if a != "-" and b != "-":
                both += 1
                blocks_good += a == b
print(
    f"F5ZOO 48 kHz discriminator: {n} accepted YSF frames, DSDcc sliced {m}; {len(pairs)} aligned."
)
print(
    f"Aligned FICH byte matches {fich_good}; DCH bytes identical in {blocks_good}/{both} mutually CRC-valid blocks."
)
assert len(pairs) >= 325 and fich_good == len(pairs) and both >= 324 and blocks_good == both


# Compare parameter extraction on identical field hard decisions. No audio is written.
def speech(command):
    result = subprocess.run(
        command,
        input=reference,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        check=True,
    )
    return [s.split()[:2] for s in result.stdout.splitlines()]


field_bits = speech([args.host, "bits"])
reference_bits = speech([args.reference])
assert field_bits == reference_bits and len(field_bits) > 1000
assert all(dt == b"2" and len(bits) == 49 for dt, bits in field_bits)
print(
    f"V/D2 field speech: {len(field_bits)}/{len(reference_bits)} recovered 49-bit units match DSDcc on identical sliced inputs."
)
