#!/usr/bin/env python3
"""Loss-free native pool replay + actual Kotlin ISM parser, no Android or radio device.

The optional user clip is never copied to project fixtures. Public synthetic signals
use the independently checked Auriol/Vauno vector in IsmRecoveryTest. No RF is emitted.
"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import tempfile
import tarfile
import shutil
import numpy as np

ROOT = Path(__file__).resolve().parents[2]
HERE = ROOT / 'tools/ism'
FIX = ROOT / 'core/src/test/resources/decoders/ism'


def run(*args, **kwargs):
    return subprocess.run([str(a) for a in args], check=True, **kwargs)


def synthetic(path, rate, encoding, amplitude, dc):
    # 42-bit Vauno example as checked using pinned rtl_433 -y (protocol 230).
    raw = bytes.fromhex('af0fa27c01c0')
    bits = [(raw[k // 8] >> (7 - k % 8)) & 1 for k in range(42)]
    segments = [(500000, False)]
    for _ in range(5):
        for bit in bits:
            segments.extend([(580, True), (4120 if bit else 2060, False)])
        segments.extend([(580, True), (9050, False)])
    segments.append((100000, False))
    rng = np.random.default_rng(433)
    with path.open('wb') as out:
        for us, on in segments:
            count = round(rate * us / 1e6)
            xy = rng.normal(0, 0.00025, (count, 2)).astype(np.float32)
            xy[:, 0] += dc[0] + (amplitude if on else 0)
            xy[:, 1] += dc[1]
            if encoding == 'cu8':
                np.rint(xy * 127.5 + 127.5).clip(0, 255).astype('u1').tofile(out)
            else:
                np.rint(xy * 32768).clip(-32768, 32767).astype('<i2').tofile(out)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--jars', type=Path, required=True, help='Coherent Kotlin compiler/runtime JAR directory')
    p.add_argument('--capture', type=Path, help='Optional original continuous 433.920 MHz SigMF archive')
    p.add_argument('--fixtures', action='store_true', help='Check all eight optional recorded fixtures (must exist)')
    a = p.parse_args()
    jars = os.pathsep.join(str(j.resolve()) for j in sorted(a.jars.glob('*.jar')))
    if not jars:
        raise SystemExit('Missing compiler/runtime JARs')
    with tempfile.TemporaryDirectory(prefix='ism-capture-pool-') as tmp:
        work = Path(tmp)
        cpp = ROOT / 'app/src/main/cpp'
        run('g++', '-std=c++17', '-O3', '-pthread', '-ffp-contract=off', '-Wall', '-Wextra', '-Werror',
            '-I' + str(cpp), HERE/'ism_capture_pool.cpp', cpp/'pool/iq_pool.cpp',
            cpp/'consumers/ism_pool_consumer.cpp', '-o', work/'replay')
        core = ROOT/'core/src/main/kotlin/dev/carpathian/sdr/core'
        d = core/'decoders'
        run('java', '-cp', jars, 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler', '-jvm-target', '17',
            '-no-stdlib', '-no-reflect', '-classpath', jars, '-d', work/'classes',
            core/'IqRatePlan.kt', core/'ProcessingRates.kt', *[d/n for n in ['PacketApi.kt','IqPacketApi.kt','IqTelemetry.kt']],
            *sorted((d/'ism').glob('*.kt')), HERE/'IsmCapturePool.kt')
        def replay(path, rate, encoding, chunk=16384):
            run(work/'replay', path, rate, encoding, work/'pulse', chunk)
            result = run('java','-cp',str(work/'classes')+os.pathsep+jars,
                         'dev.carpathian.sdr.core.decoders.ism.IsmCapturePoolKt', work/'pulse',rate,
                         capture_output=True,text=True)
            return [line.split('\t') for line in result.stdout.splitlines()]
        for rate, encoding, amp in [(1024000,'cu8',0.032),(2048000,'cu8',0.032),(2000000,'cs16',0.0045)]:
            for dc in [(0,0),(.016,.066)]:
                synthetic(work/'synthetic.iq', rate, encoding, amp, dc)
                data = replay(work/'synthetic.iq', rate, encoding)
                assert len(data)==1 and data[0][:6]==['Auriol/Vauno-TH','175','1','-9.4','62','true'],data
                assert data[0][6]=='CHECKSUM' and data[0][8]=='AF0FA27C01C0',data
                assert replay(work/'synthetic.iq',rate,encoding,257)==data, 'Caller chunk difference'
                print(f'PASS synthetic {encoding} {rate} DC={dc} exact wire/clock',flush=True)
        if a.fixtures:
            expected = {p[0]:p[1:] for line in (FIX/'expected.tsv').read_text().splitlines() if (p:=line.split('\t'))}
            for path in sorted(FIX.glob('*.cu8')):
                rate = int(path.stem.split('-')[-1]);data=replay(path,rate,'cu8')
                want = expected.get(path.name)
                if want:
                    assert len(data)==1 and data[0][:3]==[want[0],want[1],want[2].replace('-','null')],(path.name,data)
                    assert abs(float(data[0][3])-float(want[3]))<.0001,(path.name,data)
                    assert data[0][4]==want[4].replace('-','null'),(path.name,data)
                    assert data[0][5]=={'1':'true','0':'false','-':'null'}[want[5]],(path.name,data)
                else:
                    assert path.name=='wh5-1024000.cu8' and not data,(path.name,data)
                print('PASS recorded pool fixture',path.name,flush=True)
            assert len(list(FIX.glob('*.cu8')))==8
        if a.capture:
            with tarfile.open(a.capture) as t:
                m = next(x for x in t if x.name.endswith('.sigmf-meta') and x.isfile())
                meta = json.load(t.extractfile(m));g=meta['global'];c=meta['captures']
                assert len(c)==1 and c[0]['core:frequency']==433920000 and c[0]['core:sample_start']==0 and not meta.get('annotations')
                fmt={'ci16_le':'cs16','cu8':'cu8'}[g['core:datatype']];rate=int(g['core:sample_rate'])
                d=next(x for x in t.getmembers() if x.name.endswith('.sigmf-data') and x.isfile())
                with t.extractfile(d) as src,(work/'capture.iq').open('wb') as dst:shutil.copyfileobj(src,dst)
            print(json.dumps(replay(work/'capture.iq',rate,fmt),indent=2),flush=True)


if __name__=='__main__':
    main()
