#!/usr/bin/env python3
"""Replay the published packet goldens through the production JNI pool and modem."""
import argparse
import math
import os
from pathlib import Path
import subprocess
import shutil
import shlex
import sys
import tarfile
import numpy as np
from scipy.signal import resample_poly

ROOT = Path(__file__).resolve().parents[2]
CPP = ROOT / "app/src/main/cpp"
APP = ROOT / "app/src/main/java/dev/carpathian/sdr"
FIX = ROOT / "core/src/test/resources/decoders"
NAMES = dict(adsb="AdsbPoolGoldens", ais="AisPoolComparison", rs41="Rs41PoolComparison", ism="IsmPoolGoldens")

def run(args, capture=False):
    print("+", shlex.join(map(str, args)), flush=True)
    result = subprocess.run(list(map(str, args)), cwd=ROOT, stdout=subprocess.PIPE if capture else None, text=True)
    if capture:
        print(result.stdout, end="", flush=True)
    result.check_returncode()
    return result.stdout

def classpath(work=None):
    home = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
    cache = home / "caches/modules-2/files-2.1"
    core = ROOT / "core/build/libs/core.jar"
    if work is not None:
        # Gradle can replace the original jar during parallel module builds.
        copy = work / "matrix-core.jar"
        shutil.copyfile(core, copy)
        core = copy
    paths = [core]
    for group, name, ver in [
        *(("org.jetbrains.kotlin", n, "2.1.20") for n in ("kotlin-compiler-embeddable", "kotlin-stdlib", "kotlin-script-runtime")),
        ("org.jetbrains.kotlin", "kotlin-reflect", "1.6.10"), ("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"),
        ("org.jetbrains", "annotations", "13.0"), ("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.8.0"),
        ("com.google.code.gson", "gson", "2.13.1")]:
        paths.append(next((cache / group / name / ver).glob("*/*.jar")))
    return os.pathsep.join(map(str, paths))

def build(w, cp, jdk):
    flags = [os.environ.get("CXX","g++"), "-std=c++17", "-O3", "-ffp-contract=off", "-fPIC", "-shared",
             "-Wall", "-Wextra", "-Werror", "-pthread", "-I"+str(jdk/"include"), "-I"+str(jdk/"include/linux")]
    dsp = ["wp1_jni.cpp","pool_output_wait_jni.cpp","pool/iq_pool.cpp","consumers/am_consumer.cpp",
           "consumers/vfo_consumer.cpp","consumers/spectrum_consumer.cpp"]
    for d in NAMES:
        dsp += [d+"_pool_route_jni.cpp","consumers/"+d+"_pool_consumer.cpp"]
    run([*flags, *(CPP/f for f in dsp), ROOT/"tools/adsb/adsb_cf32_host_jni.cpp","-o", w/"libsdr_dsp.so"])
    run([*flags, CPP/"adsb_frontend.cpp","-o",w/"libsdr_adsb.so"])
    source = (APP/"Wp1Stream.kt").read_text()
    wp1 = w/"Wp1Native.kt"
    wp1.write_text("package dev.carpathian.sdr\n"+source[source.index("internal object Wp1Native"):source.index("/** Acquisition owns")])
    for d, name in NAMES.items():
        dest = w/d
        dest.mkdir(exist_ok=True)
        files = [wp1, APP/"PoolRoute.kt", APP/(d.capitalize()+"PoolRoute.kt"), ROOT/"tools"/d/(name+".kt")]
        if d in ("adsb","ism"): files.append(APP/"ReceivedTargetRepository.kt")
        if d == "adsb": files += [ROOT/"tools/adsb"/f for f in ("AdsbWidePool.kt","AdsbSynthetic.kt","AdsbInterpolationPool.kt")]
        run([jdk/"bin/java", "-Xmx700m","-cp",cp,"org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
             "-no-stdlib","-no-reflect","-jvm-target","17","-classpath",cp,"-d",dest,*files])

def resample(path, src, rate, signed, signed_out):
    dtype = "<i2" if signed else np.uint8
    mid = 0 if signed else 127.5
    scale = 32768 if signed else 127.5
    x = (np.fromfile(path, dtype).reshape(-1,2).astype(np.float32) - mid) / scale
    if src != rate:
        div = math.gcd(src, rate)
        x = resample_poly(x, rate // div, src // div, axis=0, window=("kaiser",8.6))
    if signed_out:
        return np.clip(np.rint(x*32768),-32768,32767).astype("<i2")
    return np.clip(np.rint(x*127.5+127.5),0,255).astype(np.uint8)

def main():
    arg = argparse.ArgumentParser()
    arg.add_argument("work",type=Path)
    arg.add_argument("--cells", type=Path, required=True, help="TSV written by DeclaredRateMatrixTest")
    arg.add_argument("--reuse-build",action="store_true")
    arg.add_argument("--protocol",choices=NAMES,action="append")
    args = arg.parse_args()
    w = args.work.resolve(); w.mkdir(exist_ok=True,parents=True)
    cp, jdk = classpath(w), Path(os.environ["JAVA_HOME"])
    if not args.reuse_build: build(w,cp,jdk)
    rows = [l.split("\t") for l in args.cells.read_text().splitlines()[1:]]
    for d in args.protocol or NAMES:
        vm = [jdk/"bin/java","-Xmx750m","-Xcheck:jni","-Djava.library.path="+str(w),
              "-cp",str(w/d)+os.pathsep+cp,"dev.carpathian.sdr."+NAMES[d]+"Kt","--matrix"]
        ref_rate = 5120000 if d=="adsb" else 1024000
        if d=="ism":
            src=w/"ism.ref"
            run([*vm,ref_rate,src,"generate"])
        elif d=="adsb":
            from importlib.util import spec_from_file_location,module_from_spec
            spec=spec_from_file_location("scene", ROOT/"tools/adsb/make_wide_scenes.py")
            scene=module_from_spec(spec);spec.loader.exec_module(scene)
            src=w/"adsb.ref"; iq=np.zeros(12000,dtype=np.complex128)
            for i,word in enumerate(scene.VECTORS): scene.add_pulses(iq,1000+i*2100,word,.65,i*5000)
            np.clip(np.rint(iq.view(np.float64)*32768),-32768,32767).astype("<i2").tofile(src)
        else: src=FIX/d/({"ais":"dual-1024000.cu8","rs41":"clean-1024000.cu8"}[d])
        rates={int(rate) for proto,rate,outcome,*_ in rows if proto==d.upper() and outcome=="eligible"}
        if d=="adsb": gold=[x.upper() for x in scene.VECTORS]
        if d=="ais": gold=[x.split("\t")[0]+":"+x.split("\t")[1].lower() for x in (FIX/d/"expected-wire.tsv").read_text().splitlines()]
        if d=="rs41":
            # The published extended wire contains correctable RS errors. Use the pinned
            # independent decoder to qualify the corrected bytes returned by the API.
            refdir=w/"rs41-oracle"
            refdir.mkdir(exist_ok=True)
            with tarfile.open(ROOT/"tools/rs41/vendor/RS-89b1ea7.tar.gz") as archive:
                archive.extractall(refdir, filter="data")
            mod=next(refdir.glob("RS-*/demod/mod"))
            run(["cc","-O2","-DINCLUDESTATIC",mod/"rs41mod.c",mod/"demod_mod.c","-lm","-o",refdir/"oracle"])
            lines=run([refdir/"oracle","-r","--ecc","--rawhex",FIX/d/"published.hex"],True).splitlines()
            gold=[line.split()[0].lower() for line in lines if line.strip() and line.split()[0].isalnum()]
            assert len(gold)==2
        base=None
        for rate in [ref_rate,*sorted(rates-{ref_rate})]:
            raw=w/"matrix.raw"
            resample(src,ref_rate,rate,d=="adsb",d=="adsb" or d=="ism" and rate==2000000).tofile(raw)
            output=run([*vm,rate,raw,4032],True)
            frames=[line.split()[1:] for line in output.splitlines() if line.startswith("FRAME ")]
            assert frames,(d,rate,"empty output")
            if d!="ism":
                assert sorted(x[0].lower() for x in frames)==sorted(x.lower() for x in gold),(d,rate,"oracle wire mismatch")
            times=[int(f[1])/rate for f in frames]; words=[x[0] for x in frames]
            if base is None: base=(words,times)
            assert words==base[0],(d,rate,"changed frame order")
            delta=max(abs(x-y) for x,y in zip(times,base[1]))
            limit={"adsb":.000002,"ais":.0003,"rs41":.0005,"ism":.001}[d]
            assert delta <= limit,(d,rate,delta)
            print(f"PASS {d.upper()} {rate} frames={len(words)} max_delta_us={delta*1e6:.3f} bound_us={limit*1e6:.0f}",flush=True)
            if d == "adsb":
                x=np.fromfile(raw,"<i2").reshape(-1,2).astype(np.float64)
                complex_samples=x[:,0]+1j*x[:,1]
                for offset in (-125000,125000):
                    # A center above 1090 puts the packet at negative baseband frequency.
                    shifted=complex_samples*np.exp(-2j*np.pi*offset*np.arange(len(x))/rate)
                    np.rint(shifted.view(np.float64)).clip(-32768,32767).astype("<i2").tofile(w/"shifted.cs16")
                    out=run([*vm,rate,w/"shifted.cs16",4032,1090000000+offset],True)
                    translated=[l.split()[1:] for l in out.splitlines() if l.startswith("FRAME ")]
                    assert [f[0] for f in translated]==words,(d,rate,offset,"frames")
                    dt=max(abs(int(f[1])/rate-t) for f,t in zip(translated,times))
                    assert dt<=limit,(d,rate,offset,dt)
                    print(f"PASS ADSB-OFFSET {rate} offset={offset} max_delta_us={dt*1e6:.3f}",flush=True)


if __name__=="__main__": main()
