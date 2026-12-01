#!/usr/bin/env python3
"""Host JDK + real image JNI smoke; pass the run_wenet_tests image-packets.bin fixture."""
import argparse,os,subprocess
from pathlib import Path
p=argparse.ArgumentParser();p.add_argument('--work',type=Path,required=True);p.add_argument('--packets',type=Path,required=True);a=p.parse_args()
r=Path(__file__).resolve().parents[2];w=a.work.resolve();w.mkdir(parents=True,exist_ok=True);jdk=Path(os.environ['JAVA_HOME'])
def run(c):print('+',*map(str,c),flush=True);subprocess.run(list(map(str,c)),check=True)
objects=[]
for name in ['ssdv','rs8']:
 o=w/(name+'.o');objects.append(o);run(['gcc','-O2','-fPIC','-DZARE_SSDV_QUIET','-c',r/f'native/ssdv/vendor/{name}.c','-o',o])
run(['g++','-std=c++17','-O2','-shared','-fPIC','-I'+str(jdk/'include'),'-I'+str(jdk/'include/linux'),r/'app/src/main/cpp/balloon_image_jni.cpp',r/'native/balloon/ssdv_assembler.cpp',*objects,'-o',w/'libballoon_image_test.so'])
run([jdk/'bin/javac','-d',w,r/'tools/balloon/jni/BalloonImageNative.java'])
run([jdk/'bin/java','-Xcheck:jni','-Djava.library.path='+str(w),'-cp',w,'dev.carpathian.sdr.BalloonImageNative',a.packets.resolve()])
