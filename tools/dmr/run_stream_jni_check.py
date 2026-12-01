#!/usr/bin/env python3
"""Production streaming JNI on host JVM; requires remodulated fixture from run_iq_validation.py."""
import argparse, os, subprocess
from pathlib import Path
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--work',type=Path,required=True)
p.add_argument('--core-jar',type=Path,required=True)
p.add_argument('--kotlin-stdlib',type=Path,required=True)
p.add_argument('--fixture',type=Path,required=True)
p.add_argument('--cmake',default='cmake')
a=p.parse_args()
root=Path(__file__).resolve().parents[2]
a.work.mkdir(parents=True,exist_ok=True)
build=a.work.resolve()
jdk=Path(os.environ['JAVA_HOME'])
def run(cmd): subprocess.run([str(x) for x in cmd],check=True)
run([a.cmake,'-S',root/'tools/dmr','-B',build,'-DDMR_BUILD_STREAM_JNI=ON','-DCMAKE_BUILD_TYPE=Release'])
run([a.cmake,'--build',build,'--target','sdr_dmr','-j2'])
cp=os.pathsep.join(str(x.resolve()) for x in [a.core_jar,a.kotlin_stdlib])
run([jdk/'bin/javac','-cp',cp,'-d',build,root/'tools/dmr/StreamJniCheck.java'])
run([jdk/'bin/java','-Djava.library.path='+str(build),'-cp',str(build)+os.pathsep+cp,'StreamJniCheck',a.fixture.resolve()])
