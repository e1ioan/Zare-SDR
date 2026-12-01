#!/usr/bin/env python3
"""Transmit published recordings through the production VFO and verify independent decoder oracles."""
import argparse
import os
import subprocess
from pathlib import Path
from scipy.io import wavfile
import numpy as np
from packet_matrix import ROOT, FIX, CPP, run, classpath

def main():
    p = argparse.ArgumentParser()
    p.add_argument("work", type=Path)
    p.add_argument("--cells", type=Path, required=True)
    p.add_argument("--reuse-build", action="store_true")
    p.add_argument("--protocol", choices=["RDS","APRS","ACARS","SSTV"], action="append")
    a = p.parse_args()
    w = a.work.resolve()
    w.mkdir(exist_ok=True, parents=True)
    cp = classpath(w)
    j = Path(os.environ["JAVA_HOME"])/"bin/java"
    if not a.reuse_build:
        run(["g++","-std=c++17","-O3","-ffp-contract=off","-pthread","-I"+str(ROOT),
             ROOT/"tools/rate_matrix/audio_frontend.cpp", CPP/"consumers/vfo_consumer.cpp",
             CPP/"consumers/am_consumer.cpp", "-o", w/"frontend"])
        run([j,"-Xmx700m","-cp",cp,"org.jetbrains.kotlin.cli.jvm.K2JVMCompiler","-no-stdlib","-no-reflect",
             "-jvm-target","17","-classpath",cp,"-d",w/"audio.jar",ROOT/"tools/rate_matrix/AudioGoldens.kt",
             ROOT/"tools/rds/NativeRdsMpxCheck.kt",ROOT/"tools/acars/AcarsHarness.kt"])
    rows = [r.split("\t") for r in a.cells.read_text().splitlines()[1:]]
    for d in a.protocol or ["RDS","APRS","ACARS","SSTV"]:
        rates = [int(r) for name,r,state,_ in rows if name==d and state=="eligible"]
        path = {"RDS":"rds/mpx_256000_snr30_ppm0_offset0.wav","APRS":"aprs/direwolf-64000.wav",
                "ACARS":"acars/acarsdec-test.wav","SSTV":"pd50-16000.wav"}[d]
        fs,y = wavfile.read(FIX/path)
        y = y.astype(np.float32)/32768
        if y.ndim == 1: y = y[:,None]
        for c in range(y.shape[1]):
            y[:,c].tofile(w/"source.f32")
            baseline = None
            for rate in [1024000]+[r for r in rates if r!=1024000]:
                run([w/"frontend",d,rate,fs,w/"source.f32",w/"out.f32"])
                entry = {"RDS":["NativeRdsMpxCheckKt",w/"out.f32"],
                         "ACARS":["AcarsHarnessKt",w/"out.f32",64000],
                         "APRS":["AudioGoldensKt",d,w/"out.f32"],
                         "SSTV":["AudioGoldensKt",d,w/"out.f32",FIX/"extra-sstv-expected.png"]}[d]
                out = run([j,"-Xmx650m","-cp",str(w/"audio.jar")+os.pathsep+cp,*entry], True)
                if d=="ACARS":
                    frames=[(l.split()[1],int(l.split()[0])) for l in out.splitlines() if l and l[0].isdigit()]
                    gold=[s.split()[2] for s in (FIX/"acars/oracle-expected.txt").read_text().splitlines() if s.split()[0]==str(c)]
                    assert sorted(k for k,_ in frames)==sorted(gold),(d,rate,c,frames)
                else:
                    frames=[(v[1],int(v[2])) for v in (l.split() for l in out.splitlines()) if v and v[0]=="FRAME"]
                    if d=="APRS":
                        assert [k for k,_ in frames]==(FIX/"aprs/expected-wire.hex").read_text().splitlines(),(d,rate)
                assert frames,(d,rate,c)
                if baseline is None: baseline=frames
                assert [k for k,_ in frames]==[k for k,_ in baseline],(d,rate,c)
                clock={"SSTV":16000,"RDS":256000,"APRS":64000,"ACARS":64000}[d]
                delta=max(abs(f[1]-b[1])/clock for f,b in zip(frames,baseline))
                tolerance={"SSTV":.002,"RDS":.002,"APRS":.001,"ACARS":.002}[d]
                assert delta<=tolerance,(d,rate,delta,tolerance)
                print(f"PASS {d} {rate} channel={c} frames={len(frames)} max_delta_us={delta*1e6:.1f}",flush=True)
if __name__=="__main__":main()
