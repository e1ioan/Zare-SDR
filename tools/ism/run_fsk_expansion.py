#!/usr/bin/env python3
"""Host RF tests for the shared FSK path. The pinned captures stay test-only."""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import tempfile

import numpy as np
from scipy.signal import resample_poly
from run_weather_expansion import run, oracle_rows, write_samples, matches, ROOT, HERE

MANIFEST = json.loads((HERE / "fsk-expansion-fixtures.json").read_text())


def checked(data):
    c = 0
    for b in data:
        c ^= b << 8
        for _ in range(8):
            c = ((c << 1) ^ (0x3d65 if c & 32768 else 0)) & 65535
    return data + (c ^ 65535).to_bytes(2,'big')


def expected(r):
    return [r['model'], int(r['id'], 16) if isinstance(r['id'], str) else r['id'],
            r.get('channel'), r.get('temperature_C'), r.get('humidity'),
            None if r['model'] == 'Fineoffset-WH51' or 'battery_ok' not in r else bool(r['battery_ok']),
            r.get('wind_avg_m_s'), r.get('wind_max_m_s'), r.get('wind_dir_deg'), r.get('rain_mm'),
            r.get('moisture'), r['battery_mV']/1000 if 'battery_mV' in r else None]


def actual(r):
    def n(s): return None if s == 'null' else float(s)
    return [r[0], int(r[1]) & 0xffffffff, n(r[2]), n(r[3]), n(r[4]),
            None if r[5] == 'null' else r[5] == 'true',
            *map(n, r[11:15]), n(r[17]), n(r[18])]


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--jars', required=True, type=Path)
    p.add_argument('--oracle', required=True, type=Path)
    p.add_argument('--fixture-repo', required=True, type=Path)
    a = p.parse_args()
    jars = os.pathsep.join(str(j.resolve()) for j in sorted(a.jars.glob('*.jar')))
    assert jars
    with tempfile.TemporaryDirectory(prefix='ism-fsk-') as tmp:
        w = Path(tmp)
        cpp = ROOT/'app/src/main/cpp'
        core = ROOT/'core/src/main/kotlin/dev/carpathian/sdr/core'
        d = core/'decoders'
        run('g++','-std=c++17','-O3','-pthread','-ffp-contract=off','-Wall','-Wextra','-Werror',
            '-I'+str(cpp), HERE/'ism_capture_pool.cpp', cpp/'pool/iq_pool.cpp',
            cpp/'consumers/ism_pool_consumer.cpp', '-o', w/'replay')
        run('java','-cp',jars,'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-jvm-target','17',
            '-no-stdlib','-no-reflect','-classpath',jars,'-d',w/'classes',core/'IqRatePlan.kt',
            core/'ProcessingRates.kt', *[d/n for n in ('PacketApi.kt','IqPacketApi.kt','IqTelemetry.kt')],
            *sorted((d/'ism').glob('*.kt')), HERE/'IsmCapturePool.kt')

        def replay(path, rate, enc, center, chunk=16384):
            r = run(w/'replay',path,rate,enc,w/'batches',chunk,center,capture_output=True,text=True)
            assert 'overflow=0 stale=0 rejected=0 skipped=0' in r.stderr, r.stderr
            z = run('java','-Xmx512m','-cp',str(w/'classes')+os.pathsep+jars,
                    'dev.carpathian.sdr.core.decoders.ism.IsmCapturePoolKt',w/'batches',rate,center,
                    capture_output=True,text=True)
            return [line.split('\t') for line in z.stdout.splitlines()]

        for name,path,rate,center,proto,count,digest in MANIFEST['cases']:
            b = run('git','-C',a.fixture_repo,'show',MANIFEST['commit']+':'+path,capture_output=True).stdout
            assert hashlib.sha256(b).hexdigest() == digest
            (w/'original.cu8').write_bytes(b)
            refs = [r for detect in ('classic','minmax') for r in oracle_rows(
                a.oracle.resolve(),proto,'-s',rate,'-Y',detect,'-r','original.cu8',cwd=w)]
            assert refs, name
            ignored_meter = proto == 104
            if ignored_meter:
                # Oracle proves the capture does contain valid meter reports.
                assert all(r['model']=='Wireless-MBus' and r['mic']=='CRC' for r in refs)
                assert len({r['data'] for r in refs}) == count
            else:
                e = [expected(r) for r in refs]
            xy = (np.frombuffer(b,np.uint8).reshape(-1,2).astype(float)-127.5)/127.5
            for out_rate,enc in [(1024000,'cu8'), * ([(2000000,'cs16'), (2048000,'cu8')]
                    if name in {'bresser5a','bresser6a','wh51a','mbusa'} else [])]:
                g = math.gcd(out_rate, rate)
                capture = w/('test.'+enc)
                write_samples(capture,resample_poly(xy,out_rate//g,rate//g,axis=0),enc)
                rows = replay(capture,out_rate,enc,center)
                if ignored_meter:
                    assert not rows, (name,out_rate,'unexpected reading')
                    assert not replay(capture,out_rate,enc,center,257)
                    print(f'PASS ignored {name} {enc} {out_rate}: {count} valid reference meter reports; zero Zare readings', flush=True)
                    continue
                assert len(rows) == count, (name,out_rate,len(rows),count)
                z = [actual(r) for r in rows]
                assert all(any(matches(x,y) for y in e) for x in z), (name,out_rate,z,e)
                assert all(any(matches(x,y) for x in z) for y in e), (name,out_rate,z,e)
                assert replay(capture,out_rate,enc,center,257) == rows, (name,out_rate,'chunk mismatch')
                print(f'PASS {name} {enc} {out_rate}: {len(rows)} reports; exact supported fields/frame and chunk invariance', flush=True)
        noise = w/'noise.cu8'
        write_samples(noise,np.random.default_rng(868).normal(0,.01,(1024000,2)),'cu8')
        assert not replay(noise,1024000,'cu8',868300000)
        print('PASS FSK noise control',flush=True)

        # Locally synthesized, fictional CRC-checked link frames only. Two
        # simultaneous carriers in the same pooled baseband, never transmitted.
        rate = 2000000
        rng = np.random.default_rng(868)
        signal = rng.normal(0,.0003,(rate//5,2)) + [.016,.066]
        for i,offset in enumerate((0,650000)):
            header = bytes.fromhex('19444304785634120107')
            body = bytes(range(16))
            wire = bytes([0xaa]*12) + bytes.fromhex('543d54cd') + checked(header) + checked(body)
            bits = np.unpackbits(np.frombuffer(wire,dtype=np.uint8)).astype(float)
            frequency = np.repeat(offset+45000*(bits*2-1),20)
            phases = np.cumsum(frequency*2*np.pi/rate)
            start = rate//10 + i*40
            signal[start:start+len(phases)] += .08*np.stack((np.cos(phases),np.sin(phases)),axis=1)
        dual = w/'dual.cs16'
        write_samples(dual,signal,'cs16')
        rows = replay(dual,rate,'cs16',868300000)
        assert not rows
        assert replay(dual,rate,'cs16',868300000,257)==rows
        print('PASS ignored simultaneous centered/adjacent meter carriers',flush=True)

        # A valid Bresser packet at the tuned center while a meter transmission
        # occupies the old automatically selected side-channel.
        mixed = rng.normal(0,.0003,(rate//5,2)) + [.016,.066]
        def add(wire,offset,period):
            bits = np.unpackbits(np.frombuffer(wire,dtype=np.uint8)).astype(float)
            frequency = np.repeat(offset+45000*(bits*2-1),period)
            phases = np.cumsum(frequency*2*np.pi/rate)
            start = rate//10
            mixed[start:start+len(phases)] += .08*np.stack((np.cos(phases),np.sin(phases)),axis=1)
        add(bytes([0xaa]*12)+bytes.fromhex('543d54cd')+checked(header)+checked(body),650000,20)
        add(bytes([0xaa]*12)+bytes.fromhex('2dd45eaa188002c318fa8ffb2768118481fff072'),0,248)
        write_samples(dual,mixed,'cs16')
        rows = replay(dual,rate,'cs16',868300000)
        assert len(rows)==1 and rows[0][0]=='Bresser-6in1' and int(rows[0][19])==868300000
        assert replay(dual,rate,'cs16',868300000,257)==rows
        print('PASS weather report survives simultaneous adjacent meter traffic',flush=True)


if __name__ == '__main__':
    main()
