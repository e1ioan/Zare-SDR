#!/usr/bin/env python3
"""Real JVM -Xcheck:jni smoke of Auto's production native pool route."""
import os,argparse,subprocess
from pathlib import Path
p=argparse.ArgumentParser();p.add_argument('--work',type=Path,required=True);p.add_argument('--wenet-work',type=Path,required=True);a=p.parse_args()
r=Path(__file__).resolve().parents[2];w=a.work.resolve();w.mkdir(parents=True,exist_ok=True);jdk=Path(os.environ['JAVA_HOME']);u=a.wenet_work.resolve()
def run(c):print('+',*map(str,c),flush=True);subprocess.run(list(map(str,c)),check=True)
objects=[]
for family,files in [('wenet',['fsk','kiss_fft','mpdecode_core','phi0']),('horus',['fsk','kiss_fft','golay23','horus_l2','horus_api'])]:
 for f in files:
  o=w/f'{family}-{f}.o';objects.append(o)
  defs=['-include',r/'native/horus/symbols.h','-DHORUS_L2_RX','-DINTERLEAVER','-DSCRAMBLER'] if family=='horus' else []
  run(['gcc','-O2','-fPIC','-DKISS_FFT_USE_ALLOCA',*defs,'-c',r/f'native/{family}/vendor/{f}.c','-o',o])
run(['g++','-std=c++17','-O2','-shared','-fPIC','-pthread','-I'+str(jdk/'include'),'-I'+str(jdk/'include/linux'),r/'tools/balloon/jni/auto_pool_stub.cpp',r/'app/src/main/cpp/consumers/wenet_pool_consumer.cpp',r/'app/src/main/cpp/pool/iq_pool.cpp',r/'native/wenet/wenet_modem.cpp',r/'native/horus/horus_modem.cpp',*objects,'-lm','-o',w/'libauto_pool_test.so'])
run([jdk/'bin/javac','-d',w,r/'tools/balloon/jni/WenetPoolNative.java'])
run([jdk/'bin/java','-Xcheck:jni','-Djava.library.path='+str(w),'-cp',w,'dev.carpathian.sdr.WenetPoolNative',u/'image-iq.cf32',u/'image-packets.bin'])
