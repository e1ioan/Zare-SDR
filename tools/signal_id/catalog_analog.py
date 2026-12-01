"""Independent analog-picture, telemetry and weather inputs for catalog_fixtures.py."""

import itertools
import math
import sys
from pathlib import Path
import numpy as np
from PIL import Image
from scipy.io import wavfile
from scipy.signal import resample_poly


def sstv(c, a):
    from catalog_fixtures import CENTER, OFFSET

    sys.path.insert(0, str((a.refs / "pysstv").resolve()))
    from pysstv import color
    from pysstv.sstv import SSTV

    resource = Path(__file__).resolve().parents[2] / "core/src/test/resources/decoders"
    variants = {
        "Robot36": "Robot 36 Color",
        "MartinM1": "Martin 1",
        "MartinM2": "Martin 2",
        "ScottieS1": "Scottie 1",
        "ScottieS2": "Scottie 2",
        "ScottieDX": "Scottie DX",
        "PD90": "PD 90",
        "PD120": "PD 120",
        "PD180": "PD 180",
        "WraaseSC2180": "Wraase SC2-180",
        "pd50": "PD 50",
        "robot72": "Robot 72 Color",
    }
    for key, label in variants.items():
        for case in ("clean", "offset-noise", "damaged", "wrong-cadence", "isolated"):
            sr = 16000
            if key in ("pd50", "robot72"):
                fr, x = wavfile.read(resource / (key + "-16000.wav"))
                assert fr == sr
                x = x[: 5 * sr].astype(float) / 32768
            else:
                cls = getattr(color, key)
                photo = Image.new("RGB", (cls.WIDTH, cls.HEIGHT), (123, 85, 194))
                encoder = cls(photo, sr, 16)
                x = np.fromiter(itertools.islice(encoder.gen_values(), 5 * sr), float)
            if case == "damaged":
                # Invert the transmitted parity tone, retaining header duration and picture.
                start = round(0.850 * sr)
                end = round(0.880 * sr)
                code = getattr(
                    getattr(color, key, None), "VIS_CODE", 93 if key == "pd50" else 12
                )
                tone = 1300 if (code & 127).bit_count() % 2 else 1100
                x[start:end] = np.sin(2 * np.pi * tone * np.arange(end - start) / sr)
            elif case == "wrong-cadence":
                # Stretch only the picture, leave VIS and the audio frequencies intact
                # outside the short insertions between scan segments.
                header = round(0.910 * sr)
                x = np.r_[
                    x[:header],
                    np.concatenate(
                        [
                            np.r_[
                                q, 0.7 * np.sin(2 * np.pi * 1800 * np.arange(480) / sr)
                            ]
                            for q in np.array_split(x[header:], 32)
                        ]
                    ),
                ]
            elif case == "isolated":
                x[round(0.910 * sr) :] = 0
            fr = 2000000 if case == "offset-noise" else 1024000
            t = np.arange(len(x) * 4) / 64000
            from catalog_fixtures import convert

            pcm = resample_poly(x, 4, 1)
            deviation = 2100 * pcm + (190 if case == "offset-noise" else 0)
            rf = 0.40 * np.exp(2j * np.pi * np.cumsum(deviation) / 64000)
            path = c.iq(
                "sstv-" + key + "-" + case,
                rf,
                64000,
                fr,
                noise=0.018 if case == "offset-noise" else 0.001,
            )
            verdict = "SSTV · " + label if case in ("clean", "offset-noise") else None
            c.window(
                "sstv-" + key + "-" + case,
                path,
                fr,
                CENTER,
                CENTER + OFFSET,
                15000,
                verdict,
            )
            if case == "clean":
                c.window(
                    "sstv-" + key + "-mid",
                    path,
                    fr,
                    CENTER,
                    CENTER + OFFSET,
                    15000,
                    None,
                    start=1.18,
                )
                if key == "Robot36":
                    c.window(
                        "sstv-width-below",
                        path,
                        fr,
                        CENTER,
                        CENTER + OFFSET,
                        9998,
                        None,
                    )
                    c.window(
                        "sstv-width-at",
                        path,
                        fr,
                        CENTER,
                        CENTER + OFFSET,
                        10000,
                        verdict,
                    )


def balloons(c, a):
    import subprocess
    from catalog_fixtures import BASE, CENTER, OFFSET

    variants = {
        "classic": (a.wenet, 1152000, 420000, "Wenet Classic"),
        "v2": (a.wenet, 960000, 350000, "Wenet v2"),
        "horus1": (a.horus, 48000, 16000, "Horus Binary v1"),
        "horus2": (a.horus, 48000, 16000, "Horus Binary v2"),
    }
    for key, (directory, fr, width, label) in variants.items():
        original = np.fromfile(directory / (key + ".cf32"), dtype="<c8")
        original *= 0.40 / np.max(np.abs(original))
        ishorus = key.startswith("horus")
        if ishorus:
            size = 22 if key == "horus1" else 32
            data = (directory / (key + ".expected")).read_bytes()[:size]
            ref = c.root / (key + ".payload")
            coded = c.root / (key + ".coded")
            ref.write_bytes(bytes([size]) + data)
            subprocess.run([directory / "reference", "encode", ref, coded], check=True)
            packet_time = coded.stat().st_size * 8 / 200
            packet_start = 480 / 200
        else:
            packet_start = 12000 / (115200 if key == "classic" else 96000)
            packet_time = (
                len(original) / fr
                - packet_start
                - 4800 / (115200 if key == "classic" else 96000)
            ) / 24
        for case in [
            "clean",
            "offset-noise",
            "late",
            "damaged",
            "fragment",
            "irregular",
        ]:
            first = 0 if not ishorus else 0.9
            src = original
            if case == "late":
                first = packet_start + 0.45 * packet_time
            if case == "damaged" and ishorus:
                # Fourth packet was independently encoded after damaging its CRC-protected payload.
                first = packet_start + 3 * packet_time - 0.25
                src = original[round(first * fr) :]
                first = 0
            elif case in ("damaged", "fragment"):
                first = 0
                n = int(packet_time * fr)
                frag = original[
                    round(packet_start * fr) : round(packet_start * fr) + n // 2
                ]
                if case == "damaged":
                    rng = np.random.default_rng(357)
                    src = np.r_[
                        original[: round(packet_start * fr)],
                        np.tile(
                            np.r_[
                                frag,
                                0.2
                                * (
                                    rng.normal(size=len(frag))
                                    + 1j * rng.normal(size=len(frag))
                                ),
                            ],
                            3,
                        ),
                    ]
                else:
                    src = np.r_[
                        original[: round(packet_start * fr)], frag, np.zeros(fr // 4)
                    ]
            elif case == "irregular":
                # Packet cadence is free. A pause before a full packet must preserve integrity.
                at = round(packet_start * fr)
                src = np.r_[src[:at], np.zeros(fr // 8), src[at:]]
                first = max(0, first - 0.1)
            src = src[round(first * fr) : round((first + 5) * fr)]
            if case == "offset-noise":
                src = src * np.exp(2j * np.pi * 210 * np.arange(len(src)) / fr)
            sr = 2000000 if case == "offset-noise" else 2048000
            path = c.iq(
                key + "-" + case,
                src,
                fr,
                sr,
                noise=0.022 if case == "offset-noise" else 0.001,
            )
            verdict = None if case in ("damaged", "fragment") else label
            c.window(
                key + "-" + case, path, sr, CENTER, CENTER + OFFSET, width, verdict
            )
            if case == "clean":
                c.window(
                    key + "-width-below",
                    path,
                    sr,
                    CENTER,
                    CENTER + OFFSET,
                    width - 2,
                    None,
                )


def weather(c, a):
    import json
    from catalog_fixtures import digest, convert

    db = json.loads(
        (
            Path(__file__).resolve().parents[2]
            / "tools/ism/fsk-expansion-fixtures.json"
        ).read_text()
    )
    models = {
        "bresser5a": "Bresser-5in1",
        "bresser6a": "Bresser-6in1",
        "wh51a": "Fineoffset-WH51",
        "mbusa": None,
    }
    for key, _, fr, rf, proto, count, h in db["cases"]:
        if key not in models:
            continue
        raw = a.refs / "ism" / (key + ".cu8")
        assert digest(raw) == h
        samples = (
            np.fromfile(raw, dtype="u1").reshape(-1, 2).astype(np.float32) / 127.5 - 1
        )
        z = samples[:, 0] + 1j * samples[:, 1]
        for case in ["clean", "offset-noise", "late", "fragment", "adjacent"]:
            sr = 2000000 if case == "offset-noise" else 1024000
            src = convert(z, fr, sr)
            offset = 20000
            if case == "fragment":
                # Strips the complete payload from every repetition.
                peak = np.abs(src)
                active = np.flatnonzero(
                    peak > max(0.04, np.percentile(peak, 95) * 0.54)
                )
                if len(active):
                    src = src[: active[0] + int(sr * 0.001)]
            if case == "late":
                src = np.r_[src[len(src) // 2 :], src[: sr // 32], src]
            if case == "offset-noise":
                src = src * np.exp(2j * np.pi * 420 * np.arange(len(src)) / sr)
            if case == "adjacent":
                strength = 0.65 / np.max(np.abs(src))
                t = np.arange(len(src)) / sr
                src = strength * src * np.exp(2j * np.pi * 302000 * t) + 0.012 * np.exp(
                    2j * np.pi * 1850 * t
                )
            src = np.r_[src, np.zeros(sr // 25)]
            path = c.iq(
                key + "-" + case,
                src,
                sr,
                sr,
                offset,
                noise=0.006 if case == "offset-noise" else 0.0004,
            )
            name = models[key] if case not in ("fragment", "adjacent") else None
            c.window(key + "-" + case, path, sr, rf - offset, rf, 350000, name)
            if case == "clean":
                c.window(key + "-width-below", path, sr, rf - offset, rf, 329998, None)
                c.window(key + "-width-at", path, sr, rf - offset, rf, 330000, name)
