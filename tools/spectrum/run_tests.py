#!/usr/bin/env python3
"""Host Welch/JNI validation and timing. Requires g++, JDK17; no device claims."""
from pathlib import Path
import os, subprocess, tempfile, sys
r=Path(__file__).resolve().parents[2]
jdk=Path(os.environ.get('JAVA_HOME') or Path('/tmp/jdk17/location.txt').read_text().strip())
sanitize='--sanitize' in sys.argv
flags=['-fsanitize=address,undefined','-fno-omit-frame-pointer'] if sanitize else []
if sanitize:
 # The hosted process tracer prevents LeakSanitizer thread enumeration.
 os.environ.setdefault('ASAN_OPTIONS','detect_leaks=0')
 print('ASan/UBSan run; LeakSanitizer disabled; timings include instrumentation.',flush=True)
with tempfile.TemporaryDirectory(prefix='zare-spectrum-') as d:
 p=Path(d)
 for source,name in [('tests/spectrum_test.cpp','single'),('tests/spectrum_welch_test.cpp','welch')]:
  subprocess.run(['g++','-std=c++17','-O3','-pthread','-Wall','-Wextra',*flags,str(r/source),'-o',str(p/name)],check=True)
  subprocess.run([str(p/name)],check=True)
 subprocess.run(['g++','-std=c++17','-O2','-shared','-fPIC','-Wall','-Wextra','-I'+str(jdk/'include'),'-I'+str(jdk/'include/linux'),str(r/'app/src/main/cpp/spectrum_jni.cpp'),'-o',str(p/'libspectrum.so')],check=True)
 subprocess.run([str(jdk/'bin/javac'),'-d',d,str(r/'tools/spectrum/NativeSpectrum.java')],check=True)
 subprocess.run([str(jdk/'bin/java'),'-Xcheck:jni','-cp',d,'dev.carpathian.sdr.NativeSpectrum',str(p/'libspectrum.so')],check=True)
