import argparse,os
from pathlib import Path
import numpy as np
from scipy.io.wavfile import read
from packet_matrix import ROOT,FIX,run,classpath
p=argparse.ArgumentParser();p.add_argument("work",type=Path);p.add_argument("--cells",type=Path,required=True);a=p.parse_args()
w=a.work.resolve();w.mkdir(exist_ok=True,parents=True)
run(["g++","-std=c++17","-O3","-ffp-contract=off","-I"+str(ROOT),ROOT/"tools/rate_matrix/acars_bank.cpp","-o",w/"bank"])
fs,x=read(FIX/"acars/acarsdec-test.wav");assert fs==12000
(x.astype(np.float32)/32768).tofile(w/"tracks")
gold=[l.split() for l in (FIX/"acars/oracle-expected.txt").read_text().splitlines()]
cp=classpath(w)
for plan,n in [("eu",4),("na",5)]:
    ref={}
    for row in a.cells.read_text().splitlines()[1:]:
        name,rate,state,*_=row.split("\t")
        if name!=plan or state!="eligible":continue
        run([w/"bank",rate,w/"tracks",str(w/"branch"),plan])
        for c in range(n):
            output=run([Path(os.environ["JAVA_HOME"])/"bin/java","-cp",str(w/"audio.jar")+os.pathsep+cp,
                        "AcarsHarnessKt",w/f"branch{c}",64000],True)
            frames=[(v[1],int(v[0])) for v in [l.split() for l in output.splitlines()] if v and v[0].isdigit()]
            assert sorted(v for v,t in frames)==sorted(word for channel,_,word in gold if int(channel)==c%4),(plan,rate,c)
            if c not in ref:ref[c]=frames
            assert [v for v,t in frames]==[v for v,t in ref[c]]
            delta=max(abs(t-b[1]) for (_,t),b in zip(frames,ref[c]))/64000
            assert delta<=.002,(plan,rate,c,delta)
            print(f"PASS ACARS-BANK {plan} {rate} branch={c} frames={len(frames)} max_delta_us={delta*1e6:.1f}",flush=True)
