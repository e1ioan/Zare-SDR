#!/usr/bin/env python3
"""Compare with pristine 235 in memory. Logs contain aggregate counts only."""
import argparse
import random
import subprocess
from pathlib import Path

p = argparse.ArgumentParser()
p.add_argument("baseline", type=Path, help="extracted pristine build 235 project")
p.add_argument("fixtures", type=Path)
p.add_argument("host", type=Path, help="output of build_host.sh")
p.add_argument("--iq", type=Path, help="original RSP1B capture, raw CS16 member")
a = p.parse_args()
base = a.baseline.resolve() / "native"
root = Path(__file__).resolve().parents[2]
out = a.host.resolve()
flags = ["c++", "-std=c++17", "-O2", "-ffp-contract=off", "-ffunction-sections",
         "-fdata-sections", "-I"+str(base/"ysf"), "-I"+str(base/"vendor/dsdcc-dmr"),
         "-I"+str(base/"dmr"), "-I"+str(base/"vendor/mbelib")]
obj = out / "speech235.o"
subprocess.run([*flags, "-Dysf=baseline", "-c", base/"ysf/speech.cpp", "-o", obj], check=True)
exe = out / "ysf-split-check"
subprocess.run([*flags, root/"tools/ysf/split_check.cpp", obj, base/"vendor/dsdcc-dmr/dmr.cpp",
                root/"native/ysf/speech.cpp", root/"native/ysf/codec.cpp",
                root/"native/common/ambe_half_rate.cpp", *[out/(n+".o") for n in
                ("mbelib","ecc","ambe3600x2450","imbe7200x4400")],
                "-Wl,--gc-sections", "-o", exe], check=True)
req = (a.fixtures/"requests.bin").read_bytes()
air = (a.fixtures/"frames.bin").read_bytes()
rows = [req[i*134:i*134+4]+air[i*120+30:(i+1)*120] for i in range(len(air)//120)]
subprocess.run([exe], input=b"".join(rows), check=True)
rng = random.Random(235)
damaged = bytearray()
for flips in range(1,129):
    for row in rows:
        data = bytearray(row)
        for j in rng.sample(range(720), flips):
            data[4+j//8] ^= 1 << (7-j%8)
        damaged.extend(data)
subprocess.run([exe], input=damaged, check=True)
if a.iq:
    with a.iq.open("rb") as iq:
        decoded = subprocess.check_output([out/"ysf-host","2048000","-373523","cs16"], stdin=iq)
    field = bytearray()
    frames = 0
    for line in decoded.splitlines():
        parts = line.split()
        if parts[0] == b"1":
            f = bytes.fromhex(parts[3].decode())
            field.extend(f + bytes.fromhex(parts[-1].decode()))
            if f[0] >> 6 == 1:
                assert f[2] & 3 == 2
                frames += 1
        else:
            field.extend(bytes(94))  # reset predictors on receiver boundary
    assert frames == 100
    subprocess.run([exe], input=field, check=True)
