#!/usr/bin/env python3
"""Host JNI privacy gate regression on generated protocol fixtures; not RF or speech qualification.
Requires NumPy (requirements-iq-test.txt), Java 17, built production JNI and core.jar.
Generate protected.dis, pi-only.dis and so-only.dis with generate_protocol_fixture.cpp first.
All generated IQ/classes stay in --work outside the project. No downloads or APK builds.
"""
import argparse
import os
from pathlib import Path
import subprocess
import numpy as np

ROOT = Path(__file__).resolve().parents[2]
p = argparse.ArgumentParser(description=__doc__)
for name in ['fixtures', 'native-build', 'core-jar', 'kotlin-stdlib', 'work']:
    p.add_argument('--' + name, type=Path, required=True)
a = p.parse_args()
a.work = a.work.resolve()
if a.work.is_relative_to(ROOT):
    raise SystemExit('Generated data must stay outside the published source')
a.work.mkdir(parents=True, exist_ok=True)
jdk = Path(os.environ['JAVA_HOME']) / 'bin'
cp = os.pathsep.join(str(x.resolve()) for x in [a.core_jar, a.kotlin_stdlib])
subprocess.run([jdk / 'javac', '-cp', cp, '-d', a.work, ROOT / 'tools/dmr/PrivacyMuteJniCheck.java'], check=True)
for mode in ['protected', 'pi-only', 'so-only']:
    dis = np.fromfile(a.fixtures / (mode + '.dis'), dtype='<i2').astype(float)
    phase = np.concatenate(([0.], np.cumsum(dis * (2 * np.pi * 4000 / (32768 * 48000)))))
    count = len(dis) * 1024000 // 48000
    output = a.work / (mode + '.cu8')
    with output.open('wb') as out:
        for start in range(0, count, 65536):
            index = np.arange(start, min(count, start + 65536), dtype=float)
            t = index * 48000 / 1024000
            left = t.astype(np.int64)
            angle = phase[left] + (phase[left + 1] - phase[left]) * (t - left) + 2 * np.pi * 100000 * index / 1024000
            iq = np.empty((len(index), 2), dtype=np.uint8)
            iq[:, 0] = np.rint(127.5 + 100 * np.cos(angle)).astype(np.uint8)
            iq[:, 1] = np.rint(127.5 + 100 * np.sin(angle)).astype(np.uint8)
            out.write(iq.tobytes())
    print(mode, flush=True)
    subprocess.run([jdk / 'java', '-Djava.library.path=' + str(a.native_build.resolve()), '-cp', str(a.work) + os.pathsep + cp, 'PrivacyMuteJniCheck', output], check=True)
