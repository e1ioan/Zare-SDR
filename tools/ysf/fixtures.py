#!/usr/bin/env python3
"""Independent frame-byte encoder. The test corpus contains synthetic data only."""
import argparse
import hashlib
import random
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def requests():
    rng = random.Random(22913)
    identity = b"CQ        TEST1     "
    relay = b"DOWN      UP        "
    gps = bytearray.fromhex("00 22 62 00 28 54 51 50 59 55 50 7e 40 35 03")
    gps.append(sum(gps) & 255)
    gps.extend(bytes(20 - len(gps)))

    def row(fi, dt, fn, ft, a, b=bytes(20), bn=0, bt=0, cm=0):
        fields = bytes(
            (fi << 6 | 2 << 4 | cm << 2 | bn, bt << 6 | fn << 3 | ft, dt, 42)
        )
        return fields + a.ljust(20, b" ") + b.ljust(20, b" ") + rng.randbytes(90)

    return [
        row(0, 0, 0, 0, identity, relay),
        row(1, 0, 0, 3, identity),
        row(1, 0, 1, 3, relay),
        row(1, 0, 2, 3, b" " * 15 + b"00007"),
        row(1, 0, 3, 3, gps),
        row(1, 2, 0, 7, b"CQ        "),
        row(1, 2, 1, 7, b"TEST1     "),
        row(1, 2, 2, 7, b"DOWN"),
        row(1, 2, 3, 7, b"UP"),
        row(1, 2, 4, 7, b" " * 10),
        row(1, 2, 5, 7, b" " * 5 + b"00007"),
        row(1, 2, 6, 7, gps[:10]),
        row(1, 2, 7, 7, gps[10:]),
        row(2, 2, 0, 0, identity, relay),
        row(0, 3, 0, 0, identity, relay),
        row(1, 3, 0, 1, b" " * 15 + b"00007"),
        row(1, 3, 0, 0, b""),
        row(1, 3, 0, 0, b""),
        row(2, 3, 0, 0, identity, relay),
        row(0, 1, 0, 0, b"0001300042TEST2     ", relay, cm=1),
        row(1, 1, 0, 2, b"0001300042TEST2     ", relay, cm=1),
        row(1, 1, 1, 2, b" " * 15 + b"00042", bytes(range(20)), cm=1),
        row(1, 1, 2, 2, bytes(range(20, 40)), bytes(range(40, 60)), cm=1),
        row(2, 1, 0, 0, b"0001300042TEST2     ", relay, cm=1),
    ]


def main():
    p = argparse.ArgumentParser()
    p.add_argument("mmdvm", type=Path)
    p.add_argument("out", type=Path)
    p.add_argument(
        "--include", type=Path, help="include directory containing nlohmann/json.hpp"
    )
    a = p.parse_args()
    a.out.mkdir(parents=True, exist_ok=True)
    exe = a.out / "ysf-oracle"
    dep = [
        "YSFFICH",
        "YSFPayload",
        "YSFConvolution",
        "Golay24128",
        "CRC",
        "AMBEFEC",
        "Hamming",
        "Utils",
    ]
    subprocess.run(
        [
            "c++",
            "-std=c++17",
            "-O2",
            "-ffunction-sections",
            "-fdata-sections",
            "-Wl,--gc-sections",
            "-I" + str(a.mmdvm),
            *(["-I" + str(a.include)] if a.include else []),
            str(Path(__file__).with_name("oracle.cpp")),
            *[str(a.mmdvm / (s + ".cpp")) for s in dep],
            "-o",
            str(exe),
        ],
        check=True,
    )
    rows = requests()
    air = subprocess.check_output([exe], input=b"".join(rows))
    assert len(air) == 120 * len(rows)
    (a.out / "frames.bin").write_bytes(air)
    (a.out / "requests.bin").write_bytes(b"".join(rows))
    assert (
        hashlib.sha256(air).hexdigest()
        == "b7572867e07deac6d497a2e176ca1189b137da72d7c6b85dc7a0c0a5746f25d5"
    )
    assert (
        hashlib.sha256(b"".join(rows)).hexdigest()
        == "20b623fcb48a0eeb3dd1a5712c6042bbe166b02bbe004943c0df5182df9895a3"
    )
    print(len(rows), "frames", hashlib.sha256(air).hexdigest())


if __name__ == "__main__":
    main()
