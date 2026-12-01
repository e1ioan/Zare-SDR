#!/usr/bin/env python3
"""Build a test-only binary with observation hooks in a private copy of pinned DSDcc."""
import argparse, re, subprocess
from pathlib import Path

p = argparse.ArgumentParser()
p.add_argument("dsdcc", type=Path)
p.add_argument("mbe", type=Path)
p.add_argument("out", type=Path)
a = p.parse_args()
out = a.out.resolve()
out.mkdir(parents=True, exist_ok=True)
d = a.dsdcc.resolve()
m = a.mbe.resolve()
flags = ["-O2", "-ffp-contract=off", "-I" + str(d), "-I" + str(m)]
s = (
    (d / "ysf.cpp")
    .read_text()
    .replace(
        '#include "ysf.h"',
        'extern int feedDibit;\nvoid referenceDibit(int,int);\n#include "ysf.h"',
    )
    .replace(
        "unsigned char dibit = m_dsdDecoder->m_dsdSymbol.getDibit();",
        "unsigned char dibit = feedDibit<0 ? m_dsdDecoder->m_dsdSymbol.getDibit() : feedDibit; referenceDibit(m_symbolIndex,dibit);",
    )
)
(out / "ysf.cpp").write_text(s)
s = (d / "dsd_mbe.cpp").read_text()
for fn, hook in [
    ("processFrame", "traceMatrix(ambe_fr);"),
    ("processData", "traceBits(imbe_data,ambe_data);"),
]:
    i = s.index("void DSDMBEDecoder::" + fn + "(")
    i = s.index("{", i) + 1
    s = s[:i] + "\n    " + hook + " return;\n" + s[i:]
(out / "dsd_mbe.cpp").write_text(
    "void traceMatrix(char[4][24]);\nvoid traceBits(char*,char*);\n" + s
)
# Align excitation only. Keep the independent parameter decoder and original bit allocation.
s = (
    (m / "mbelib.c")
    .read_text()
    .replace(
        "static float\nmbe_rand()",
        "extern float referenceRandom(void);\nstatic float\nmbe_rand()",
    )
    .replace(
        "return ((float) rand () / (float) RAND_MAX);", "return referenceRandom();"
    )
)
(out / "mbelib.c").write_text(s)
objs = []
for name in ("mbelib", "ecc", "ambe3600x2450", "imbe7200x4400"):
    obj = out / (name + ".o")
    subprocess.run(
        [
            "cc",
            *flags,
            "-c",
            str((out if name == "mbelib" else m) / (name + ".c")),
            "-o",
            str(obj),
        ],
        check=True,
    )
    objs.append(str(obj))
sources = re.search(
    r"set\(dsdcc_SOURCES(.*?)\)", (d / "CMakeLists.txt").read_text(), re.S
)[1].split()
subprocess.run(
    [
        "c++",
        "-std=c++17",
        *flags,
        *[str((out if s in ("ysf.cpp", "dsd_mbe.cpp") else d) / s) for s in sources],
        str(Path(__file__).with_name("reference.cpp")),
        *objs,
        "-lm",
        "-o",
        str(out / "reference"),
    ],
    check=True,
)
