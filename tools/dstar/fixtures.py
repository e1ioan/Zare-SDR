"""Recreate the synthetic checked-in interoperability vector from local pinned source trees."""

import argparse
import hashlib
from pathlib import Path
import re
import subprocess
import tempfile

p = argparse.ArgumentParser()
p.add_argument("mmdvmhost", type=Path)
p.add_argument("firmware", type=Path)
p.add_argument("output", type=Path)
a = p.parse_args()
here = Path(__file__).resolve().parent
with tempfile.TemporaryDirectory() as tmp:
    d = Path(tmp)
    text = (a.firmware / "DStarTX.cpp").read_text()
    tables = text[
        text.index("const uint8_t BIT_MASK_TABLE") : text.index("CDStarTX::CDStarTX")
    ]
    fun = text[
        text.index("void CDStarTX::txHeader") : text.index("void CDStarTX::writeByte")
    ]
    (d / "tx.cpp").write_text(
        "#include <cstdint>\n"
        + tables
        + fun.replace("CDStarTX::txHeader", "encodeHeader").replace(
            "out) const", "out)"
        )
    )
    cmd = [
        "c++",
        "-O2",
        "-std=c++17",
        "-ffunction-sections",
        "-Wl,--gc-sections",
        "-I",
        str(a.mmdvmhost),
        str(here / "oracle.cpp"),
        str(d / "tx.cpp"),
    ]
    for name in ("DStarHeader", "DStarSlowData", "CRC"):
        src = (
            (a.mmdvmhost / (name + ".cpp")).read_text().replace('#include "Log.h"', "")
        )
        obj = d / (name + ".cpp")
        obj.write_text(src)
        cmd.append(str(obj))
    subprocess.run(cmd + ["-o", str(d / "tx")], check=True)
    data = subprocess.check_output([str(d / "tx")])
    a.output.write_bytes(data)
    bad = subprocess.check_output([str(d / "tx"), "bad-pfcs"])
    a.output.with_name("mmdvm-bad.bin").write_bytes(bad)
    print(len(data), hashlib.sha256(data).hexdigest(), hashlib.sha256(bad).hexdigest())
