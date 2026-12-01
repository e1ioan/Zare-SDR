"""Run clean upstream Golay/LDPC vectors at every declared acquisition clock."""
import argparse
import sys
from pathlib import Path
from packet_matrix import ROOT,run
p=argparse.ArgumentParser()
p.add_argument("work",type=Path)
p.add_argument("--cells",type=Path,required=True)
a=p.parse_args()
w=a.work.resolve()
rows=[r.split("\t") for r in a.cells.read_text().splitlines()[1:]]
rates=[int(r) for d,r,state,_ in rows if d=="BALLOON" and state=="eligible"]
b=w/"wenet"
obj=[b/(s+".o") for s in ("fsk","kiss_fft","mpdecode_core","phi0","horus-fsk","horus-kiss_fft","horus-golay23","horus-horus_l2","horus-horus_api")]
run(["g++","-std=c++17","-O3","-ffp-contract=off","-I"+str(ROOT),ROOT/"tools/rate_matrix/balloon_matrix.cpp",
     ROOT/"native/wenet/wenet_modem.cpp",ROOT/"native/horus/horus_modem.cpp",*obj,"-lm","-o",w/"balloon-matrix"])
qualified=set()
for profile,fs,sub in [("classic",1152000,"wenet"),("v2",960000,"wenet"),("horus1",48000,"horus"),("horus2",48000,"horus")]:
    ref=None
    for rate in [2048000]+[r for r in rates if r!=2048000]:
        out=run([w/"balloon-matrix",profile,rate,fs,w/sub/(profile+".cf32"),w/"balloon-out.bin"],True)
        if "INELIGIBLE" in out: continue
        assert (w/"balloon-out.bin").read_bytes()==(w/sub/(profile+".expected")).read_bytes(),(profile,rate)
        stamps=[int(l.split()[1])/rate for l in out.splitlines() if l.startswith("FRAME ")]
        assert stamps
        if ref is None: ref=stamps
        delta=max(abs(x-y) for x,y in zip(stamps,ref))
        limit=.02 if profile.startswith("horus") else .002
        assert len(stamps)==len(ref) and delta<=limit,(profile,rate,delta)
        qualified.add(rate)
        print(f"PASS BALLOON {rate} profile={profile} frames={len(stamps)} max_delta_us={delta*1e6:.2f}",flush=True)
assert qualified==set(rates)
