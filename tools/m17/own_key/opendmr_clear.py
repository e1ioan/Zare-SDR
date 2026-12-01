"""Check clear OpenDMR firmware frames through the production RF worker at 250 kS/s."""

from pathlib import Path
import subprocess
import sys

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from rf import iq, wire

repo, work = map(lambda name: Path(name).resolve(), sys.argv[1:])
pin = subprocess.check_output(
    ["git", "-C", repo, "rev-parse", "HEAD"], text=True
).strip()
assert pin == "9346b7b807b2c3f8dd7a29ff4cbc2017dd6a7823"
out = work / "opendmr-check"
out.mkdir(exist_ok=True)
services = repo / "src/services"
for name, sources in (("c2enc_run", ["c2enc", "c2dec"]), ("m17_tx_test", ["m17_core"])):
    subprocess.run(
        [
            "cc",
            "-O2",
            "-I",
            services,
            repo / f"m17/c/{name}.c",
            *(services / f"{source}.c" for source in sources),
            "-lm",
            "-o",
            out / name,
        ],
        check=True,
    )
subprocess.run(
    [
        "ffmpeg",
        "-v",
        "error",
        "-y",
        "-f",
        "lavfi",
        "-i",
        "flite=text='Open D M R voice test':voice=slt",
        "-ar",
        "8000",
        "-ac",
        "1",
        "-f",
        "s16le",
        out / "voice.raw",
    ],
    check=True,
)
subprocess.run([out / "c2enc_run", out / "voice.raw", out / "voice.bits"], check=True)
subprocess.run(
    [out / "m17_tx_test", out / "voice.bits", out / "frames.txt", "YO2ZAR"], check=True
)
symbols = [bytes([3, 253]) * 96]
levels = [1, 3, 255, 253]
for line in (out / "frames.txt").read_text().splitlines():
    _, count, value = line.split()
    frame = bytes.fromhex(value)
    assert len(frame) == int(count) == 48
    symbols.append(
        bytes(levels[(byte >> shift) & 3] for byte in frame for shift in (6, 4, 2, 0))
    )
signal = iq(np.frombuffer(b"".join(symbols), np.int8), 250000)
rows = (
    subprocess.check_output(
        [work / "host/pool_frames", "250000", "2"],
        input=wire(signal, "cu8") + b"\x80\x80" * 20000,
    )
    .decode()
    .splitlines()
)
lsf = [bytes.fromhex(line.split()[3]) for line in rows if line.startswith("1 1 ")]
assert len(lsf) == 1 and lsf[0][12:14] == bytes.fromhex("0005")
received = [
    bytes.fromhex(line.split()[3])[2:18] for line in rows if line.startswith("2 1 ")
]
bits = (out / "voice.bits").read_bytes()
expected = len(bits) // 16
assert (
    expected > 0
    and len(received) == expected
    and b"".join(received) == bits[: 16 * expected]
)
print(
    f"PASS OpenDMR clear firmware TX: {expected} complete Codec 2 3200 payloads matched at 250 kS/s"
)
