#!/usr/bin/env python3
"""Production output/DSP host test. AAudio is stubbed; this is not a device test."""
from pathlib import Path
import os,subprocess,tempfile
root=Path(__file__).resolve().parents[1]
jdk=Path(os.environ.get('JAVA_HOME') or Path('/tmp/jdk17/location.txt').read_text().strip())
with tempfile.TemporaryDirectory(prefix='zare-output-routes-') as directory:
    binary=Path(directory)/'audio-route-test'
    subprocess.run(['g++','-std=c++17','-O2','-pthread','-I'+str(jdk/'include'),'-I'+str(jdk/'include/linux'),'-I'+str(root/'tests/jni_tap'),str(root/'tests/audio_route_test.cpp'),'-o',str(binary)],check=True)
    subprocess.run([str(binary)],check=True)
