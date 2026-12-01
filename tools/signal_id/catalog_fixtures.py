#!/usr/bin/env python3
"""Generate replay manifests using external encoders and recorded IQ. Never import the matcher."""
import argparse
import hashlib
import itertools
import json
import math
import re
import subprocess
import sys
from pathlib import Path

import numpy as np
from scipy.ndimage import gaussian_filter1d
from scipy.signal import resample_poly
from catalog_analog import sstv, balloons, weather

ROOT = Path(__file__).resolve().parents[2]
U8 = np.uint8
PINS = dict(
    dsdcc="f27b32d2df131ae3a376fe72d3fb880ae1f9ede1",
    mixalot="beae13525fecd4e62819a6b6b4544a9185835182",
    pysstv="c264d6a3c198af852d87df8af737ffb1443f610e",
    mmdvm="94d81993023fe26a56fd4960fd0f94f4c024b31b",
)
BASE = 1024000
CENTER = 433400000
OFFSET = 38000


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def bits(value, length):
    return np.array(list(map(int, f"{value:0{length}b}")), dtype=U8)


def poly(value, divisor):
    while value.bit_length() >= divisor.bit_length():
        value ^= divisor << (value.bit_length() - divisor.bit_length())
    return value


def convert(z, fr, to):
    if fr == to:
        return z.astype(np.complex64)
    d = math.gcd(fr, to)
    return resample_poly(z, to // d, fr // d).astype(np.complex64)


class Corpus:
    def __init__(self, root):
        self.root = root.resolve()
        self.root.mkdir(exist_ok=True, parents=True)
        self.rows = []
        self.hashes = {}

    def write(self, name, z):
        path = self.root / (name + ".cu8")
        iq = np.stack((z.real, z.imag), axis=-1)
        np.rint(np.clip(iq * 127.5 + 127.5, 0, 255)).astype(U8).tofile(path)
        self.hashes[path.name] = digest(path)
        return path

    def window(
        self,
        name,
        path,
        rate,
        center,
        target,
        width,
        expected,
        start=0,
        duration=5,
        detail=None,
    ):
        begin = round(start * rate)
        count = min(round(duration * rate), path.stat().st_size // 2 - begin)
        assert count > 0
        self.rows.append(
            dict(
                name=name,
                file=str(path.resolve()),
                dataOffset=0,
                width=2,
                rate=rate,
                center=center,
                target=target,
                bandwidth=rate,
                selectedWidth=width,
                start=begin,
                samples=count,
                expected=expected,
                detail=detail,
            )
        )

    def finish(self):
        (self.root / "catalog.json").write_text(json.dumps(self.rows, indent=2) + "\n")
        (self.root / "sha256.json").write_text(
            json.dumps(self.hashes, sort_keys=True, indent=2) + "\n"
        )

    def iq(self, name, z, sr, rate=BASE, offset=OFFSET, noise=0.002):
        z = convert(z, sr, rate)
        z *= np.exp(2j * np.pi * (offset / rate) * np.arange(len(z)))
        rng = np.random.default_rng(32512)
        z += noise * (rng.standard_normal(len(z)) + 1j * rng.standard_normal(len(z)))
        return self.write(name, z)


def oracle(a, out):
    m = a.mmdvm
    d = a.refs / "dsdcc"
    includes = [
        p
        for p in [m / "include", m.parent / "include", Path("/usr/include")]
        if (p / "nlohmann/json.hpp").exists()
    ]
    sources = [
        "P25NID",
        "P25Utils",
        "BCH",
        "YSFFICH",
        "YSFConvolution",
        "Golay24128",
        "CRC",
        "NXDNLICH",
        "Utils",
    ]
    exe = out / "catalog-oracle"
    subprocess.run(
        [
            "c++",
            "-std=c++17",
            "-O2",
            "-ffunction-sections",
            "-fdata-sections",
            "-Wl,--gc-sections",
            "-I" + str(m),
            "-I" + str(d),
            *["-I" + str(p) for p in includes],
            str(Path(__file__).with_name("catalog_oracle.cpp")),
            str(d / "fec.cpp"),
            *[str(m / (s + ".cpp")) for s in sources],
            "-o",
            str(exe),
        ],
        check=True,
    )

    def get(name):
        return np.frombuffer(subprocess.check_output([exe, name]), dtype=U8)

    scramble = (
        (m / "NXDNControl.cpp")
        .read_text()
        .split("SCRAMBLER[] = {", 1)[1]
        .split("}", 1)[0]
    )
    nxdn = get("nxdn") ^ np.array(
        [int(v, 16) for v in re.findall("0x([\\dA-Fa-f]+)", scramble)], dtype=U8
    )
    p25 = [np.unpackbits(get(s)) for s in ["p25a", "p25b"]]
    ysf = np.unpackbits(get("ysf"))
    nx = np.unpackbits(nxdn)
    dstar = np.unpackbits(get("dstar"), bitorder="little")
    hamming = get("hamming").reshape(256, 12)
    line = next(
        l for l in (d / "dsd_sync.cpp").read_text().splitlines() if "SyncDPMRFS2:" in l
    )
    signs = [int(x) for x in re.findall(r"\b[13]\b", line.split("}")[0])][-12:]
    sync = bits(int("".join(f"{v:02b}" for v in signs), 2), 24)
    dpmr = []
    for fn in [0, 2]:
        data = (fn << 39) | 0x1567058B1
        block = bits(data << 7 | poly(data << 7, 0x89), 48)
        code = hamming[np.packbits(block)].T.reshape(-1).copy()
        pn = np.ones(10, dtype=U8)
        for j in range(len(code)):
            code[j] ^= pn[1]
            pn = np.r_[pn[1:], pn[1] ^ pn[5]]
        dpmr.append(np.r_[sync, code, np.zeros(768 - 96, dtype=U8)])
    source = (a.refs / "mixalot/lib/flexencode_impl.cc").read_text()
    vectors = dict(re.findall(r'(\w+)\s*=\s*get_vec\("([01]+)"\)', source))
    flex = []
    for frame in range(4):
        fiw = frame << 8
        fiw |= (~sum((fiw >> i) & 15 for i in range(4, 21, 4))) & 15
        data = int(f"{fiw:021b}"[::-1], 2)
        word = (data << 10) | poly(data << 10, int("3551", 8))
        fiwbits = bits((word << 1) | (word.bit_count() % 2), 32)
        hdr = np.array(
            list(map(int, vectors["a1"] + vectors["b"] + vectors["a1_inv"])), dtype=U8
        )
        flex.append(np.r_[hdr, fiwbits, np.zeros(3000 - 112, dtype=U8)])
    return {
        "p25": (p25, 4800, 600.0, 57, 24, 10000, "P25 Phase 1"),
        "nxdn48": ([nx], 2400, 400.0, 18, 10, 6250, "NXDN 6.25 kHz"),
        "nxdn96": ([nx], 4800, 800.0, 18, 10, 12500, "NXDN 12.5 kHz"),
        "dpmr": (dpmr, 2400, 400.0, 48, 12, 6250, "dPMR"),
        "dstar": ([dstar], 4800, 1200.0, 0, 0, 8000, "D-STAR DV"),
        "ysf": ([ysf], 4800, 900.0, 120, 20, 12500, "Yaesu System Fusion"),
        "flex": (flex, 1600, 4200.0, 112, 80, 12500, "FLEX 1600/2"),
    }


def framed(c, profiles):
    for name, (
        templates,
        baud,
        delta,
        keep,
        check,
        width,
        expected,
    ) in profiles.items():
        binary = name in ("dstar", "flex")
        alphabet = np.array([1, -1]) if binary else np.array([1, 3, -1, -3])
        for case in ["clean", "offset-noise", "isolated", "wrong-cadence", "damaged"]:
            rng = np.random.default_rng(348772)
            repeats = 3 if name == "flex" else 6
            air = []
            for i in range(repeats):
                b = templates[i % len(templates)].copy()
                symbols = (b if binary else 2 * b[::2] + b[1::2]).copy()
                if name != "dstar":
                    symbols[keep:] = rng.integers(
                        len(alphabet), size=len(symbols) - keep
                    )
                if case == "damaged":
                    ix = (
                        96 + 72
                        if name == "dstar"
                        else (check + 18 if name == "flex" else check + 2)
                    )
                    if name == "dstar":
                        symbols[ix : ix + 8] = bits(0x70, 8)[::-1]
                    else:
                        symbols[ix] ^= 1
                if case == "isolated" and i > 0:
                    ix = 72 if name == "dstar" else 0
                    symbols[ix + 3] ^= 1
                if case == "wrong-cadence":
                    symbols = np.r_[symbols, rng.integers(len(alphabet), size=15)]
                air.extend(symbols)
            prefix = rng.integers(len(alphabet), size=round(0.08 * baud))
            symbols = np.r_[prefix, air].astype(int)
            t = np.arange(math.ceil(len(symbols) * 64000 / baud)) / 64000
            freq = (
                delta
                * alphabet[
                    symbols[
                        np.minimum(np.floor(t * baud).astype(int), len(symbols) - 1)
                    ]
                ]
            )
            freq = gaussian_filter1d(
                freq, 64000 / baud * (0.22 if name == "dstar" else 0.10)
            )
            if case == "offset-noise":
                freq = -(freq + 210)
            rf = 0.42 * np.exp(2j * np.pi * np.cumsum(freq) / 64000)
            sr = 2000000 if case == "offset-noise" else BASE
            path = c.iq(
                name + "-" + case,
                rf,
                64000,
                sr,
                noise=0.035 if case == "offset-noise" else 0.002,
            )
            verdict = expected if case in ("clean", "offset-noise") else None
            c.window(
                name + "-" + case,
                path,
                sr,
                CENTER,
                CENTER + OFFSET,
                max(15000, width),
                verdict,
            )
            if case == "clean":
                c.window(
                    name + "-late",
                    path,
                    sr,
                    CENTER,
                    CENTER + OFFSET,
                    max(15000, width),
                    expected,
                    start=0.23,
                )
                c.window(
                    name + "-width-below",
                    path,
                    sr,
                    CENTER,
                    CENTER + OFFSET,
                    width - 2,
                    None,
                )
                c.window(
                    name + "-width-at",
                    path,
                    sr,
                    CENTER,
                    CENTER + OFFSET,
                    width,
                    expected,
                )


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("out", type=Path)
    p.add_argument("--mmdvm", type=Path, required=True)
    p.add_argument("--refs", type=Path, required=True)
    p.add_argument("--wenet", type=Path, required=True)
    p.add_argument("--horus", type=Path, required=True)
    p.add_argument("--parts", default="air,balloon,sstv,ism")
    a = p.parse_args()
    for k, v in PINS.items():
        root = a.mmdvm if k == "mmdvm" else a.refs / k
        assert (
            subprocess.check_output(
                ["git", "-C", str(root), "rev-parse", "HEAD"], text=True
            ).strip()
            == v
        ), k
    c = Corpus(a.out)
    parts = a.parts.split(",")
    if "air" in parts:
        framed(c, oracle(a, c.root))
    if "sstv" in parts:
        sstv(c, a)
    if "balloon" in parts:
        balloons(c, a)
    if "ism" in parts:
        weather(c, a)
    c.finish()


if __name__ == "__main__":
    main()
