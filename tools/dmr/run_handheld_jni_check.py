#!/usr/bin/env python3
"""Production handheld JNI contract on host JVM, not a physical-phone test."""
import argparse,os,subprocess
from pathlib import Path
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--work',required=True,type=Path);p.add_argument('--fixtures-work',required=True,type=Path)
p.add_argument('--core-jar',required=True,type=Path);p.add_argument('--kotlin-stdlib',required=True,type=Path);p.add_argument('--cmake',default='cmake');a=p.parse_args()
r=Path(__file__).resolve().parents[2];w=a.work.resolve();w.mkdir(exist_ok=True,parents=True)
if w.is_relative_to(r):raise SystemExit('Host work directory must be outside source')
def run(cmd):subprocess.run([str(x) for x in cmd],check=True)
run([a.cmake,'-S',r/'tools/dmr','-B',w,'-DDMR_BUILD_STREAM_JNI=ON','-DCMAKE_BUILD_TYPE=Release'])
run([a.cmake,'--build',w,'--target','sdr_dmr','-j2'])
jdk=Path(os.environ['JAVA_HOME']);cp=os.pathsep.join(str(x.resolve()) for x in [a.core_jar,a.kotlin_stdlib])
run([jdk/'bin/javac','-cp',cp,'-d',w,r/'tools/dmr/HandheldJniCheck.java'])
run([jdk/'bin/java','-Djava.library.path='+str(w),'-cp',str(w)+os.pathsep+cp,'HandheldJniCheck',*[a.fixtures_work.resolve()/(mode+'-1024000.cu8') for mode in ['handheld-ms','handheld-direct-slot1','handheld-direct-slot2']]])
