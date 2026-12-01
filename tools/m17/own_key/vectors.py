"""Generate stream fixtures with libm17 at the pinned revision. Test inputs only."""

import argparse
import ctypes as C
import json
import re
import subprocess
import sys
from pathlib import Path
import numpy as np
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from rf import iq, wire

KEYS = [
    bytes.fromhex(k)
    for k in (
        "a7",
        "00a7",
        "0000a7",
        "00112233445566778899aabbccddeeff",
        "00112233445566778899aabbccddeeff1021324354657687",
        "00112233445566778899aabbccddeeff102132435465768798a9bacbdcedfe0f",
    )
]
NONCE = bytes.fromhex("0c0012340123456789abcdef2468")
PREAMBLE = bytes([3, 253]) * 96


def profile_type(profile, data_type):
    family, subtype = divmod(profile - 1, 3)
    return (7 << 7) | (subtype << 5) | ((family + 1) << 3) | (data_type << 1) | 1


def mask(profile, key, meta, wire_fn):
    fn = wire_fn & 0x7FFF
    if profile > 3:
        ctr = meta + fn.to_bytes(2, "big")
        return Cipher(algorithms.AES(key), modes.ECB()).encryptor().update(ctr)
    # Fibonacci register expressed as an MSB-first list, independent of the receiver's jump table.
    width = len(key) * 8
    period = (1 << width) - 1
    taps = ((8, 6, 5, 4), (16, 15, 13, 4), (24, 23, 22, 17))[profile - 1]
    register = [(int.from_bytes(key, "big") >> i) & 1 for i in reversed(range(width))]
    out = np.empty(128, np.uint8)
    skip = (128 * fn) % period
    for bit in range(skip + 128):
        feedback = 0
        for tap in taps:
            feedback ^= register[width - tap]
        register = register[1:] + [feedback]
        if bit >= skip:
            out[bit - skip] = feedback
    return np.packbits(out).tobytes()


class Factory:
    def __init__(self, lib, oracle):
        self.tx = C.CDLL(str(lib.resolve()))
        self.dsd = C.CDLL(str(oracle.resolve()))
        self.dsd.oracle.argtypes = [
            C.c_int,
            C.c_void_p,
            C.c_void_p,
            C.c_uint16,
            C.c_void_p,
        ]
        self.tx.set_LSF.argtypes = [
            C.c_void_p,
            C.c_char_p,
            C.c_char_p,
            C.c_uint16,
            C.c_void_p,
        ]
        self.tx.gen_frame_i8.argtypes = [
            C.c_void_p,
            C.c_void_p,
            C.c_int,
            C.c_void_p,
            C.c_uint8,
            C.c_uint16,
        ]
        end = (C.c_int8 * 192)()
        self.tx.gen_eot_i8(end, C.byref(C.c_uint32()))
        self.end = bytes(end)

    def lsf(self, typ, meta):
        b = (C.c_uint8 * 30)()
        assert self.tx.set_LSF(b, b"YO2ZAR", b"@ALL", typ, meta) == 0
        return bytes(b)

    def frame(self, lsf, kind, payload=b"", i=0, fn=0):
        b = (C.c_int8 * 192)()
        assert self.tx.gen_frame_i8(b, payload, kind, lsf, i, fn) == 0
        return bytes(b)

    def cipher(self, p, meta, fn, data):
        key = KEYS[p - 1]
        encrypted = bytes(a ^ b for a, b in zip(data, mask(p, key, meta, fn)))
        other = (C.c_ubyte * 16).from_buffer_copy(data)
        assert (
            self.dsd.oracle(p, key, meta, fn, other) == 1 and bytes(other) == encrypted
        )
        return encrypted


def main():
    ap = argparse.ArgumentParser()
    for k in ["libm17", "dsd", "build", "out"]:
        ap.add_argument(k, type=Path)
    a = ap.parse_args()
    out = a.out.resolve()
    out.mkdir(exist_ok=True, parents=True)
    f = Factory(a.libm17, a.dsd)
    root = Path(__file__).resolve().parents[3]
    rates = list(
        map(
            int,
            re.findall(
                r"^SDR_INPUT_RATE\((\d+)",
                (root / "native/common/input_rates.def").read_text(),
                re.M,
            ),
        )
    )
    answers = []
    for p, key in enumerate(KEYS, 1):
        ref = []
        group = []
        # Each profile carries all three supported stream data types.
        for dt in (2, 3, 1):
            typ = profile_type(p, dt)
            lsf = f.lsf(typ, NONCE)
            symbols = [PREAMBLE, f.frame(lsf, 0)]
            for i in range(4):
                fn = 254 + i | (0x8000 if i == 3 else 0)
                plain = bytes(
                    (17 * p + 23 * dt + 11 * i + 5 * j) % 256 for j in range(16)
                )
                cipher = f.cipher(p, NONCE, fn, plain)
                symbols.append(f.frame(lsf, 1, cipher, i, fn))
                ref.append(f"{dt} {plain.hex()}")
            group.append(b"".join(symbols + [f.end]))
        (out / f"p{p}.txt").write_text("\n".join(ref) + "\n")
        for fn, nonce in [
            (0, NONCE),
            (255, NONCE),
            (256, NONCE),
            (0x7123, NONCE),
            (0xF123, NONCE),
            (0x100, NONCE[::-1]),
        ]:
            plain = bytes(range(16))
            typ = profile_type(p, 2)
            answers.append(
                dict(
                    profile=p,
                    key=key.hex(),
                    type=f"{typ:04x}",
                    lsf=f.lsf(typ, nonce).hex(),
                    meta=nonce.hex(),
                    fn=f"{fn:04x}",
                    plain=plain.hex(),
                    expected_recovered=plain.hex(),
                    cipher=f.cipher(p, nonce, fn, plain).hex(),
                )
            )
        for rate in rates:
            # No IQ is kept after one pool run. Independent calls have 80 ms of idle IQ.
            rf = [iq(np.frombuffer(s, np.int8), rate, cfo=80) for s in group]
            for fmt, width in [("cu8", 2), ("cs16", 4), ("cf32", 8)]:
                quiet = (b"\x80" if fmt == "cu8" else b"\0") * (
                    width * (rate * 8 // 100)
                )
                with (out / f"rx-{p}-{rate}-{fmt}.txt").open("wb") as frames:
                    with subprocess.Popen(
                        [a.build / "pool_frames", str(rate), str(width)],
                        stdin=subprocess.PIPE,
                        stdout=frames,
                    ) as run:
                        for signal in rf:
                            run.stdin.write(quiet)
                            run.stdin.write(wire(signal, fmt))
                        run.stdin.write(quiet)
                        run.stdin.close()
                        if run.wait():
                            raise RuntimeError("pool worker failed")
        print("Generated and cross-checked profile", p, flush=True)
    (out / "answers.json").write_text(json.dumps(answers, indent=2) + "\n")
    (out / "answers.tsv").write_text(
        "".join(
            "\t".join(
                str(a[k]) for k in ["profile", "key", "lsf", "fn", "plain", "cipher"]
            )
            + "\n"
            for a in answers
        )
    )


if __name__ == "__main__":
    main()
