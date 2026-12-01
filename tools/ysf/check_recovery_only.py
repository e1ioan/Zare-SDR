#!/usr/bin/env python3
"""Build in a source tree that physically excludes all codec/vendor sources."""
import argparse
import shutil
import subprocess
import tempfile
from pathlib import Path

p = argparse.ArgumentParser()
p.add_argument("fixtures", type=Path)
p.add_argument("baseline_host", type=Path, help="pristine 235 ysf-host")
a = p.parse_args()
root = Path(__file__).resolve().parents[2]
air = (a.fixtures/"frames.bin").read_bytes()
req = (a.fixtures/"requests.bin").read_bytes()
lines = iter(subprocess.check_output([a.baseline_host,"bits"],input=air).decode().splitlines())
cases = []
for i in range(len(air)//120):
    fi, fn, dt, _ = req[134*i:134*i+4]
    dt &= 3
    if fi >> 6 != 1 or dt == 1:
        continue
    for n in range(3 if dt==3 and (fn&63)==1 else 0,5):
        mode, bits, good, corrections, pcm = next(lines).split()
        assert int(mode)==dt
        if dt != 0:
            continue
        # These 20 synthetic units have zero C0 flips (split_check.cpp oracle).
        start = i*120+30+18*n+9
        cases.append((air[start:start+9], int(bits+"0000000",2).to_bytes(7,"big"),int(corrections)))
assert next(lines,None) is None and len(cases)==20

def values(data):
    return ",".join(str(b) for b in data)

with tempfile.TemporaryDirectory() as tmp:
    work = Path(tmp)
    for name in ("native/ysf/frame.h","native/ysf/speech.h","native/ysf/speech.cpp",
                 "native/common/ambe_half_rate.h","native/common/ambe_half_rate.cpp",
                 "native/common/speech_unit.h","tools/ysf/without_codec.cpp"):
        path = work/name
        path.parent.mkdir(parents=True,exist_ok=True)
        shutil.copyfile(root/name,path)
    standin = work/"fixture.cpp"
    standin.write_text('#include "native/common/ambe_half_rate.h"\n#include <cstdlib>\n'
        'namespace zare::speech { HalfRate recoverAmbeHalfRate(const std::array<uint8_t,9>& a){\n'
        + ''.join('if (a == std::array<uint8_t,9>{'+values(key)+'}) return {{'
                  +values(value)+'},{0,'+str(total)+',false}};\n' for key,value,total in cases)
        +'std::abort(); }}\n')
    outputs = []
    for helper in (standin,work/"native/common/ambe_half_rate.cpp"):
        exe = work/"check"
        subprocess.run(["c++","-std=c++17","-O2",work/"tools/ysf/without_codec.cpp",
                        work/"native/ysf/speech.cpp",helper,"-o",exe],check=True)
        outputs.append(subprocess.check_output([exe,"units"],input=air))
        symbols = subprocess.check_output(["nm","-C",exe])
        assert b"mbe_process" not in symbols and b"mbe_ecc" not in symbols
    assert outputs[0]==outputs[1]
    print(outputs[1].decode().splitlines()[-1])
    print("Fixture-backed V/D1 double and actual common helper matched, no vendor sources present")
