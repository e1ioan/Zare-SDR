"""Create a USB-free SigMF containing clear and protected synthesized speech."""

import argparse
import ctypes as C
import ctypes.util
from io import BytesIO
import json
from pathlib import Path
import subprocess
import tarfile
import numpy as np
from vectors import Factory, NONCE, PREAMBLE, profile_type, iq, wire


def encode(text, high):
    cmd = [
        "ffmpeg",
        "-v",
        "error",
        "-f",
        "lavfi",
        "-i",
        f"flite=text='{text}':voice=slt",
        "-ac",
        "1",
        "-ar",
        "8000",
        "-f",
        "s16le",
        "-",
    ]
    sound = np.frombuffer(subprocess.check_output(cmd), dtype="<i2")
    sound = np.rint(
        sound.astype(float) * 22000 / np.max(np.abs(sound.astype(float)))
    ).astype("<i2")
    sound = np.pad(sound, (1600, 1600 + (-len(sound)) % 320))
    codec = C.CDLL(ctypes.util.find_library("codec2"))
    codec.codec2_create.restype = C.c_void_p
    codec.codec2_encode.argtypes = [C.c_void_p, C.c_void_p, C.c_void_p]
    codec.codec2_destroy.argtypes = [C.c_void_p]
    h = codec.codec2_create(0 if high else 2)
    assert h
    result = []
    try:
        for chunk in sound.reshape((-1, 320)):
            word = bytearray()
            for part in np.split(chunk, 2 if high else 1):
                b = (C.c_ubyte * 8)()
                codec.codec2_encode(h, b, part.ctypes.data)
                word.extend(b)
            result.append(bytes(word))
    finally:
        codec.codec2_destroy(h)
    return result


def main():
    ap = argparse.ArgumentParser()
    for x in ["libm17", "dsd", "out"]:
        ap.add_argument(x, type=Path)
    a = ap.parse_args()
    f = Factory(a.libm17, a.dsd)
    rate = 250000
    raw = bytearray()
    annotations = []
    a.out.mkdir(exist_ok=True, parents=True)
    calls = [
        (True, False, "Clear audio. M seventeen key test.", 3),
        (True, True, "Encrypted voice. Porto test. One two three four five.", 3),
        (False, True, "Voice and data. Key applied. Five four three two one.", 2),
        (True, False, "Back to clear audio. End of test.", 1),
    ]
    raw.extend(b"\x80\x80" * rate)
    expected = []
    for i, (high, protected, text, pause) in enumerate(calls):
        dt = 2 if high else 3
        typ = profile_type(4, dt) if protected else (7 << 7) | (dt << 1) | 1
        meta = bytes([NONCE[0] ^ i]) + NONCE[1:] if protected else bytes(14)
        link = f.lsf(typ, meta)
        symbols = [PREAMBLE, f.frame(link, 0)]
        words = encode(text, high)
        for j, encoded in enumerate(words):
            plain = encoded if high else encoded + f"AUX {j:04d}".encode()
            fn = j | (0x8000 if j == len(words) - 1 else 0)
            payload = f.cipher(4, meta, fn, plain) if protected else plain
            symbols.append(f.frame(link, 1, payload, j % 6, fn))
            expected.append(f"{i} {dt} {int(protected)} {plain.hex()}")
        symbols.append(f.end)
        signal = wire(
            iq(np.frombuffer(b"".join(symbols), np.int8), rate, cfo=80), "cu8"
        )
        annotations.append(
            {
                "core:sample_start": len(raw) // 2,
                "core:sample_count": len(signal) // 2,
                "core:label": ("AES-128" if protected else "Clear") + " · " + text,
            }
        )
        raw.extend(signal)
        raw.extend(b"\x80\x80" * (pause * rate))
    # Metadata describes the transmissions; no key or vault reference goes in the recording.
    meta = {
        "global": {
            "core:version": "1.2.5",
            "core:datatype": "cu8",
            "core:sample_rate": rate,
            "core:description": "Synthesized M17 speech and auxiliary data, clear and AES-128.",
            "core:hw": "Software test generator",
            "zare:m17_encrypted_stream_observed": True,
            "core:extensions": [{"name": "zare", "version": "1.0.0", "optional": True}],
            "zare:receiver": {
                "mode": "NFM",
                "nfmBandwidthHz": 12500,
                "amBandwidthHz": 10000,
                "ssbBandwidthHz": 2800,
                "squelchEnabled": False,
                "squelchDbfs": -50,
                "amAgc": True,
                "offsetHz": 0,
            },
        },
        "captures": [{"core:sample_start": 0, "core:frequency": 433450000}],
        "annotations": annotations,
    }
    dest = a.out / "M17-own-key-phone.sigmf"
    with tarfile.open(dest, "w:", format=tarfile.USTAR_FORMAT) as t:
        for name, content in [
            ("recording.sigmf-data", raw),
            ("recording.sigmf-meta", json.dumps(meta).encode()),
        ]:
            info = tarfile.TarInfo(name)
            info.size = len(content)
            t.addfile(info, BytesIO(content))
    (a.out / "phone-plain.txt").write_text("\n".join(expected) + "\n")
    print(
        dest,
        len(raw) // 2 / rate,
        [(x["core:sample_start"] / rate, x["core:label"]) for x in annotations],
    )


if __name__ == "__main__":
    main()
