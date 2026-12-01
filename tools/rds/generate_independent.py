#!/usr/bin/env python3
"""Offline independent encoder fixtures. GPL-3.0-or-later, test tooling only.
Requires gcc, Python, NumPy, SciPy. No decoder code or local bit encoder imports.
PiFmRds supplies complete checkwords, scheduling, differential encoding and
shaped biphase waveform. This script only changes sample rate and adds a
specified channel impairment and unrelated FM multiplex components.
"""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import wave
import numpy as np
from scipy.signal import resample_poly

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
VENDOR = HERE / 'vendor/pifmrds'
OUT = ROOT / 'core/src/test/resources/decoders/rds'
PIN = '777f8e52648b88156483d067e24e0b8682abe8c1'

def main():
    OUT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as temp:
        temp = Path(temp)
        subprocess.run(['gcc', '-O2', '-Dtime=fixture_time', '-I', str(VENDOR),
                        '-c', str(VENDOR/'rds.c'), '-o', str(temp/'rds.o')], check=True)
        subprocess.run(['gcc', '-O2', '-I', str(VENDOR), str(HERE/'pifmrds_fixture.c'),
                        str(temp/'rds.o'), str(VENDOR/'rds_strings.c'),
                        str(VENDOR/'waveforms.c'), '-o', str(temp/'encode')], check=True)
        env = dict(os.environ, TZ='UTC')
        for arg, name in [('bits', 'pifmrds_a.bits'), ('version-b', 'pifmrds_b.bits'),
                          ('boundary', 'pifmrds_boundary.bits')]:
            (OUT/name).write_bytes(subprocess.check_output([str(temp/'encode'), arg], env=env))
        samples = np.frombuffer(subprocess.check_output([str(temp/'encode')], env=env), dtype='=f4')
    manifests = []
    for rate, noisy in [(171000, False), (256000, False), (256000, True)]:
        # 200 ppm sampling clock error scales carrier and symbol clock together.
        rds = resample_poly(samples, 5000, 5001) if noisy else samples
        from math import gcd
        g = gcd(rate, 228000)
        rds = resample_poly(rds, rate//g, 228000//g).astype(np.float64)
        t = np.arange(len(rds))/rate
        rds *= .06 if noisy else .25
        result = rds + .1*np.sin(2*np.pi*19000*t) + .2*np.sin(2*np.pi*1100*t)
        result += .5*np.cos(2*np.pi*38000*t)*np.sin(2*np.pi*14500*t)
        if noisy:
            result += np.random.default_rng(6206).normal(0,.004,len(result))
        name = f'pifmrds_{rate}_{"noisy" if noisy else "clean"}.wav'
        assert np.max(np.abs(result)) < 1
        with wave.open(str(OUT/name), 'wb') as w:
            w.setnchannels(1); w.setsampwidth(2); w.setframerate(rate)
            w.writeframes((result*32767).astype('<i2').tobytes())
        manifests.append(dict(file=name, rate=rate, samples=len(result),
            rds_multiplier=.06 if noisy else .25, sample_clock_ppm=200 if noisy else 0,
            awgn_std=.004 if noisy else 0, rng_seed=6206 if noisy else None,
            sha256=hashlib.sha256((OUT/name).read_bytes()).hexdigest()))
    (OUT/'pifmrds_expected.json').write_text(json.dumps(dict(
        provenance='PiFmRds upstream encoder; synthetic, not off-air', revision=PIN,
        license='GPL-3.0-or-later (test-only vendor and driver)',
        pi='D3C2', ps='PIFM RDS', rt='INDEPENDENT RDS', pty=0, tp=True, ta=True,
        b_vector_ps='PIFM RDS', b_vector_rt='OK', fixtures=manifests),indent=2)+'\n')
    print(json.dumps(manifests, indent=2))

if __name__ == '__main__':
    main()
