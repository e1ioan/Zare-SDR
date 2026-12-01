#!/usr/bin/env python3
"""Original-IQ width controls, a discontinuity and independent SSDV content validation."""
import argparse
import ast
import binascii
import ctypes
import json
import struct
import subprocess
from pathlib import Path

import numpy as np
from catalog_fixtures import Corpus, CENTER, OFFSET


def main():
    p = argparse.ArgumentParser(description=__doc__)
    for n in ("out", "field", "air", "wenet", "image"):
        p.add_argument(n, type=Path)
    a = p.parse_args()
    c = Corpus(a.out)
    field = json.loads(a.field.read_text())
    ais = next(r for r in field if r["name"] == "ais-live-capture@161975000+0")
    for width, verdict in [
        (4000, None),
        (26998, None),
        (27000, "AIS A"),
        (40000, "AIS A"),
    ]:
        c.rows.append(
            dict(
                ais,
                name="ais-neighbor-" + str(width),
                target=161979000,
                selectedWidth=width,
                expected=verdict,
                detail="Identical IQ, target 4 kHz above AIS A. Lane requires 9.5 kHz each side.",
            )
        )
    # The first and second NID/FSW belong to distinct continuous segments. Neither may win.
    air = json.loads((a.air / "catalog.json").read_text())
    row = next(r for r in air if r["name"] == "p25-clean")
    c.rows.append(
        dict(
            row,
            name="p25-split-across-gap",
            samples=round(0.39 * row["rate"]),
            gapAt=round(0.22 * row["rate"]),
            expected=None,
        )
    )
    for key in ["p25", "nxdn48", "nxdn96", "dpmr", "dstar", "ysf"]:
        row = next(r for r in air if r["name"] == key + "-clean")
        raw = np.fromfile(row["file"], dtype="u1").reshape(-1, 2)
        z = (
            raw[:, 0].astype(float) - 127.5 + 1j * (raw[:, 1].astype(float) - 127.5)
        ) / 127.5
        repeats = int(np.ceil(3 * row["rate"] / len(z)))
        path = c.write(key + "-stream", np.tile(z, repeats)[: 3 * row["rate"]])
        c.window(
            key + "-stream",
            path,
            row["rate"],
            row["center"],
            row["target"],
            row["selectedWidth"],
            row["expected"],
        )
    actual = np.fromfile(a.image / "image-iq.cf32", dtype="<c8")
    image = c.iq("wenet-v2-image", actual * 0.4 / max(abs(actual)), 2000000, 2000000)
    c.window(
        "wenet-v2-image",
        image,
        2000000,
        CENTER,
        CENTER + OFFSET,
        350000,
        "Wenet v2 · SSDV",
    )
    # Use the pinned transmitter itself, with a valid transport CRC/FEC around a fake image marker.
    u = a.wenet / "upstream"
    lib = ctypes.CDLL(str((a.wenet / "tx.so").resolve()))
    lib.encode.argtypes = [ctypes.c_void_p, ctypes.c_void_p]

    def ldpc(data):
        bits = np.unpackbits(np.frombuffer(data, dtype="u1"))
        parity = np.zeros(516, dtype="u1")
        lib.encode(bits.ctypes.data, parity.ctypes.data)
        return np.packbits(parity).tobytes()

    def method(path, cls, name):
        tree = ast.parse(path.read_text())
        classdef = next(
            n for n in tree.body if isinstance(n, ast.ClassDef) and n.name == cls
        )
        fn = next(
            n
            for n in classdef.body
            if isinstance(n, ast.FunctionDef) and n.name == name
        )
        env = dict(struct=struct, ldpc_encode=ldpc)
        exec(
            compile(
                ast.fix_missing_locations(ast.Module(body=[fn], type_ignores=[])),
                str(path),
                "exec",
            ),
            env,
        )
        return env[name]

    frame = method(u / "tx/PacketTX.py", "PacketTX", "frame_packet")
    from types import SimpleNamespace

    radio = SimpleNamespace()
    scramble = method(u / "tx/radio_wrappers.py", "RFM98W_I2S", "scramble")
    radio.scramble = lambda data: scramble(radio, data)
    tx = SimpleNamespace(
        payload_length=256,
        preamble=b"\x55" * 16,
        unique_word=bytes.fromhex("abcdef01"),
        crc16=lambda x: binascii.crc_hqx(x, 0xFFFF),
        radio=radio,
    )
    rng = np.random.default_rng(731)
    packet = b"\x55\x67" + rng.integers(256, size=254, dtype="u1").tobytes()
    payload = frame(tx, packet, fec=True)
    bits = np.r_[
        rng.integers(0, 2, 12000, dtype="u1"),
        np.unpackbits(np.frombuffer(payload * 7, "u1")),
        np.tile([0, 1], 2400),
    ]
    bits = np.pad(bits, (0, (-len(bits)) % 48)).astype("u1")
    bitfile = c.root / "image-marker.bits"
    mod = c.root / "image-marker.cf32"
    bits.tofile(bitfile)
    subprocess.run([a.wenet / "reference", "mod", "960000", bitfile, mod], check=True)
    z = np.fromfile(mod, "<c8")
    z *= np.exp(-2j * np.pi * 0.25 * np.arange(len(z)))
    path = c.iq("wenet-marker", z * 0.4 / max(abs(z)), 960000, 2000000)
    c.window("wenet-marker", path, 2000000, CENTER, CENTER + OFFSET, 350000, "Wenet v2")
    c.finish()


if __name__ == "__main__":
    main()
