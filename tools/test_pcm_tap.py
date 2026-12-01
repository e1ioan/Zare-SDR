#!/usr/bin/env python3
"""Linux/JDK17/g++ JNI smoke test; AAudio is stubbed, production JNI and DSP are real."""
from pathlib import Path
import os,subprocess,tempfile
root=Path(__file__).resolve().parents[1]
jdk=Path(os.environ.get('JAVA_HOME') or Path('/tmp/jdk17/location.txt').read_text().strip())
with tempfile.TemporaryDirectory(prefix='zare-pcm-tap-') as directory:
    directory=Path(directory)
    subprocess.run(['g++','-std=c++17','-O2','-shared','-fPIC','-pthread','-Wall','-Wextra',
                    '-I'+str(jdk/'include'),'-I'+str(jdk/'include/linux'),'-I'+str(root/'tests/jni_tap'),
                    str(root/'app/src/main/cpp/audio_jni.cpp'),'-o',str(directory/'libsdr_tap_test.so')],check=True)
    subprocess.run([str(jdk/'bin/javac'),'-d',str(directory),str(root/'tests/jni_tap/NativeAudio.java')],check=True)
    subprocess.run([str(jdk/'bin/java'),'-Djava.library.path='+str(directory),'-cp',str(directory),'dev.carpathian.sdr.NativeAudio'],check=True)
