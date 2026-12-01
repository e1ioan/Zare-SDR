#!/usr/bin/env python3
"""Portable engine tests and independent oracle/native AM checks; never builds an APK.
Requires Python 3, Java 17+, gcc/g++; downloads SHA-pinned test-only Maven jars.
Use --deps /path/to/cached/jars for offline execution after populating the cache.
"""
import argparse
import array
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import urllib.request
import wave
import zipfile

ROOT = Path(__file__).resolve().parents[2]
HERE = ROOT / 'tools/acars'
FIX = ROOT / 'core/src/test/resources/decoders/acars'

def run(args, **kwargs):
    return subprocess.run([str(a) for a in args], cwd=kwargs.pop('cwd', ROOT), check=True, **kwargs)

def fixture_channels():
    with wave.open(str(FIX/'acarsdec-test.wav')) as w:
        assert (w.getnchannels(),w.getsampwidth(),w.getframerate()) == (4,2,12000)
        x = array.array('h',w.readframes(w.getnframes()))
        if sys.byteorder != 'little': x.byteswap()
    return [[v/32768 for v in x[c::4]] for c in range(4)]

def floats(path, values):
    a=array.array('f',values)
    if sys.byteorder != 'little': a.byteswap()
    path.write_bytes(a.tobytes())

def resample(x, rate):
    # Supplemental interpolation of an independently recorded waveform, not a new encoder.
    for n in range(len(x)*rate//12000):
        t=n*12000/rate; k=int(t); a=x[k]; b=x[min(k+1,len(x)-1)]
        yield a+(b-a)*(t-k)

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--deps',type=Path,default=Path(tempfile.gettempdir())/'zare-acars-jars')
    parser.add_argument('--all-core',action='store_true',help='also run the existing core regression suite')
    parser.add_argument('--iq-bench',action='store_true',help='also benchmark sustained multichannel IQ, including paced worker input')
    parser.add_argument('--compare-035',action='store_true',help='compare warmed CPU against frozen 0.35 on identical IQ')
    parser.add_argument('--native-lib',type=Path,help='host library directory for native differential checks')
    args=parser.parse_args()
    args.deps.mkdir(parents=True,exist_ok=True)
    for name, entry in json.loads((HERE/'test-dependencies.json').read_text()).items():
        dest=args.deps/name
        if not dest.exists():
            print('Downloading test dependency:',name,flush=True)
            with urllib.request.urlopen('https://repo.maven.apache.org/maven2/'+entry['maven_path'],timeout=90) as r:
                data=r.read()
            if hashlib.sha256(data).hexdigest()!=entry['sha256']: raise ValueError('Dependency hash mismatch: '+name)
            dest.write_bytes(data)
        if hashlib.sha256(dest.read_bytes()).hexdigest()!=entry['sha256']: raise ValueError('Cached dependency hash mismatch: '+name)
    for name, digest in json.loads((FIX/'SHA256SUMS.json').read_text()).items():
        assert hashlib.sha256((ROOT/name).read_bytes()).hexdigest()==digest, name
    expected=[tuple(line.split(' ')) for line in (FIX/'oracle-expected.txt').read_text().splitlines()]
    assert len(expected)==7 and all(e[1]=='0' for e in expected)
    jars=os.pathsep.join(str(p.resolve()) for p in args.deps.glob('*.jar'))
    channels=fixture_channels()
    with tempfile.TemporaryDirectory(prefix='zare-acars-tests-') as temp:
        temp=Path(temp); classes=temp/'classes'; classes.mkdir()
        if args.all_core:
            java_sources=sorted((ROOT/'core/src/main/java').rglob('*.java'))
            if java_sources:
                run(['java','-cp',jars,'org.eclipse.jdt.internal.compiler.batch.Main','-17','-nowarn','-classpath',jars,'-d',classes,*java_sources])
            sources=sorted((ROOT/'core/src/main/kotlin').rglob('*.kt'))+sorted((ROOT/'core/src/test/kotlin').rglob('*.kt'))
            tests=[]
            for p in (ROOT/'core/src/test/kotlin').rglob('*Test.kt'):
                s=p.read_text(); match=re.search(r'^package\s+([\w.]+)',s,re.M)
                tests.append((match.group(1)+'.' if match else '')+p.stem)
        else:
            base=ROOT/'core/src/main/kotlin/dev/carpathian/sdr/core/decoders'
            sources=[base.parent/'ProcessingRates.kt',base.parent/'IqRatePlan.kt',base/'PcmWork.kt',base/'PacketApi.kt',base/'IqPacketApi.kt',base/'IqTelemetry.kt',base/'PacketHost.kt',base/'IqPacketHost.kt']+sorted((base/'acars').glob('*.kt'))
            sources+=list((ROOT/'core/src/test/kotlin/dev/carpathian/sdr/core/decoders/acars').glob('*.kt'))
            tests=['dev.carpathian.sdr.core.decoders.acars.AcarsTest','dev.carpathian.sdr.core.decoders.acars.AcarsIqTest','dev.carpathian.sdr.core.decoders.acars.AcarsOptimizationTest']
        sources.append(HERE/'AcarsHarness.kt')
        sources.append(HERE/'AcarsNativeComparison.kt')
        # Separate JVM entry point; fixture generator is test-only source.
        sources.append(HERE/'AcarsIqBenchmark.kt')
        sources.append(HERE/'AcarsOptimizationBenchmark.kt')
        run(['java','-cp',jars,'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-jvm-target','17','-no-stdlib','-no-reflect','-classpath',str(classes)+os.pathsep+jars,'-d',classes,*sources])
        cp=str(classes)+os.pathsep+jars+os.pathsep+str(ROOT/'core/src/test/resources')
        run(['java','-cp',cp,'org.junit.runner.JUnitCore',*sorted(tests)],cwd=ROOT/'core')
        def decode(path,rate,profile=False):
            command=['java','-cp',cp,'AcarsHarnessKt',str(path),str(rate)]
            if profile and hasattr(os,'wait4'):
                # Per-child CPU/RSS, not the compiler process's cumulative resource usage.
                with tempfile.TemporaryFile(mode='w+') as stdout, tempfile.TemporaryFile(mode='w+') as stderr:
                    child=subprocess.Popen(command,cwd=ROOT,stdout=stdout,stderr=stderr)
                    _,status,usage=os.wait4(child.pid,0)
                    child.returncode=os.waitstatus_to_exitcode(status)
                    if child.returncode: raise RuntimeError('Benchmark failed: '+str(child.returncode))
                    stdout.seek(0); stderr.seek(0); output=stdout.read(); diagnostic=stderr.read()
                print(f'host child CPU user={usage.ru_utime:.3f}s system={usage.ru_stime:.3f}s peakRSS_native_units={usage.ru_maxrss} (KiB on Linux)',flush=True)
            else:
                result=run(command,capture_output=True,text=True)
                output=result.stdout;diagnostic=result.stderr
            print(diagnostic.strip(),flush=True)
            return sorted(line.split('\t')[1] for line in output.splitlines())
        # Rebuild the external oracle from complete, unchanged, pinned upstream source.
        with zipfile.ZipFile(HERE/'vendor/acarsdec-a417fa27.zip') as z:
            upstream_wav=next(n for n in z.namelist() if n.endswith('/test.wav'))
            assert z.read(upstream_wav)==(FIX/'acarsdec-test.wav').read_bytes()
            z.extractall(temp/'oracle')
        vendor=next((temp/'oracle').iterdir())
        oracle=temp/'oracle-bin'
        run(['gcc','-O2','-ffunction-sections','-fdata-sections','-Wl,--gc-sections','-pthread','-I',vendor,HERE/'oracle_driver.c',*[vendor/f for f in ['acars.c','msk.c','statsd.c']],'-lm','-o',oracle])
        interleaved=temp/'four-channel.f32'
        floats(interleaved,(channels[c][n] for n in range(len(channels[0])) for c in range(4)))
        output=run([oracle,interleaved],capture_output=True,text=True).stdout.splitlines()
        assert sorted(output)==sorted(' '.join(e) for e in expected),'Independent oracle output changed'
        print('PASS: external oracle matches all 7 golden blocks',flush=True)
        for rate in [12000,24000,44100,48000,64000,96000]:
            for c in range(4):
                path=temp/f'ch{c}-{rate}.f32';floats(path,resample(channels[c],rate))
                assert decode(path,rate)==sorted(e[2] for e in expected if e[0]==str(c)),(rate,c)
        print('PASS: 7/7 independent blocks at all 6 advertised PCM rates',flush=True)
        native=temp/'am-tap'
        run(['g++','-O2','-std=c++17','-I',ROOT/'app/src/main/cpp',HERE/'am_tap.cpp','-o',native])
        for rate,c,agc,offset in [(1024000,0,1,25000),(2048000,0,1,-25000),(1024000,1,0,0),(2048000,1,0,25000)]:
            source=temp/f'original-ch{c}.f32';floats(source,channels[c])
            dest=temp/f'native-{rate}-{c}-{agc}.f32'
            run([native,source,dest,rate,agc,offset])
            assert decode(dest,64000)==sorted(e[2] for e in expected if e[0]==str(c)),(rate,c,agc,offset)
        print('PASS: actual native AM frontend, both CU8 rates, AGC on/off and channel offsets',flush=True)
        path=temp/'sustained-64k.f32'
        one=list(resample(channels[0],64000));floats(path,(v for _ in range(15) for v in one))
        assert len(decode(path,64000,profile=True))==30
        print('PASS: sustained 64.6-second recorded-audio input, 30 blocks',flush=True)
        if args.native_lib:
            run(['java','-Djava.library.path='+str(args.native_lib.resolve()),'-cp',cp,'AcarsNativeComparisonKt'])
        if args.iq_bench:
            run(['java','-Xmx256m','-cp',cp,'AcarsIqBenchmarkKt','eu-acars','5'])
            run(['java','-Xmx256m','-cp',cp,'AcarsIqBenchmarkKt','na-acars-main','5'])
            run(['java','-Xmx256m','-cp',cp,'AcarsIqBenchmarkKt','eu-acars','3','paced'])
        if args.compare_035:
            run(['java','-Xmx256m','-cp',cp,'AcarsOptimizationBenchmarkKt','eu-acars'])
            run(['java','-Xmx256m','-cp',cp,'AcarsOptimizationBenchmarkKt','na-acars-main'])

if __name__ == '__main__': main()
