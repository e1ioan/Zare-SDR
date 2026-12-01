#!/usr/bin/env python3
"""Host tests of production mailbox and JNI with a fake RTL device, no USB claim."""
from pathlib import Path
import os,subprocess,tempfile
r=Path(__file__).resolve().parents[2];jdk=Path(os.environ['JAVA_HOME'])
with tempfile.TemporaryDirectory(prefix='zare-usb-mailbox-') as temp:
 t=Path(temp)
 subprocess.run(['g++','-std=c++17','-O2','-pthread','-fsanitize=address,undefined','-fno-omit-frame-pointer',str(r/'app/src/test/cpp/usb_iq_mailbox_test.cpp'),'-o',str(t/'test')],check=True)
 # LeakSanitizer cannot enumerate threads under the hosted process tracer.
 # AddressSanitizer/UBSan remain active; fake JNI checks device lifetime counts.
 test_env=os.environ.copy();test_env['ASAN_OPTIONS']='detect_leaks=0'
 subprocess.run([str(t/'test')],check=True,env=test_env)
 subprocess.run(['g++','-std=c++17','-O2','-shared','-fPIC','-pthread','-I'+str(jdk/'include'),'-I'+str(jdk/'include/linux'),'-I'+str(r/'native/vendor/rtl-sdr-2.0.2/include'),str(r/'app/src/main/cpp/rtl_usb_jni.cpp'),str(r/'app/src/test/cpp/fake_rtl_usb.cpp'),'-o',str(t/'libfake_rtl_usb.so')],check=True)
 subprocess.run([str(jdk/'bin/javac'),'-d',str(t),str(r/'tools/usb/NativeRtl.java')],check=True)
 subprocess.run([str(jdk/'bin/java'),'-Djava.library.path='+str(t),'-cp',str(t),'dev.carpathian.sdr.NativeRtl'],check=True)
