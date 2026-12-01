"""Compare the portable D-STAR profile with the independent DSDcc/mbelib whole-frame path."""

import hashlib
from pathlib import Path
import re
import subprocess
import sys
import tempfile

here = Path(__file__).resolve().parent
root = here.parents[1]
dsdcc, mbe, gateway = map(Path, sys.argv[1:])
table = (dsdcc / "dstar.cpp").read_text()
src = root / "native/vendor/mbelib"
with tempfile.TemporaryDirectory() as tmp:
    out = Path(tmp)
    schedule = ""
    for name in ("dW", "dX"):
        row = re.search(
            r"const int DSDDstar::" + name + r"\[72\] = (\{.*?\});", table, re.S
        )[1]
        schedule += f"constexpr int {name}[72]={row};\n"
    (out / "reference_schedule.h").write_text(schedule)
    flags = ["-O2", "-ffp-contract=off", "-ffunction-sections", "-fdata-sections"]
    objects = []
    for name in ("ambe3600x2400", "ecc", "mbelib"):
        # Reference channel decoding and synthesis are upstream. Only the common PRNG is
        # Zare's pinned deterministic replacement, seeded identically for the two paths.
        origin = src if name == "mbelib" else mbe
        obj = out / (name + ".o")
        subprocess.run(
            ["cc", *flags, "-c", origin / (name + ".c"), "-o", obj], check=True
        )
        objects.append(obj)
    subprocess.run(
        [
            "c++",
            "-std=c++17",
            *flags,
            "-I",
            out,
            here / "speech_oracle.cpp",
            root / "native/common/ambe_half_rate.cpp",
            root / "native/dstar/codec.cpp",
            *objects,
            "-Wl,--gc-sections",
            "-lm",
            "-o",
            out / "compare",
        ],
        check=True,
    )
    recording = gateway / "Data/en_GB.ambe"
    if (
        hashlib.sha256(recording.read_bytes()).hexdigest()
        != "0ed9c1317e4e222597d28f293bed91c43b529aefae75dbb2385d69521209a569"
    ):
        raise ValueError("Unexpected en_GB.ambe reference")
    subprocess.run([out / "compare", recording], check=True, stdout=subprocess.DEVNULL)
