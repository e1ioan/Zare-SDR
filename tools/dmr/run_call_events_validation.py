#!/usr/bin/env python3
"""Host-only API7 event validation; first run run_validation + run_aes_validation in --work.
All recordings, generated speech/IQ and oracle checkouts remain outside the source tree.
"""
import argparse, hashlib, json, os, subprocess
from pathlib import Path
from run_handheld_validation import modulate
ROOT=Path(__file__).resolve().parents[2]
def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('--work',required=True,type=Path);p.add_argument('--cmake',default='cmake');p.add_argument('--core-jar',type=Path);p.add_argument('--kotlin-stdlib',type=Path);a=p.parse_args();w=a.work.resolve();t=ROOT/'tools/dmr';b=w/'events-build';m=w/'mmdvm_oracle'
 if w.is_relative_to(ROOT):raise SystemExit('Work directory must be outside source')
 for f in ['aes.dis','aes-reference.ambe.csv','mmdvm_oracle/RS129.cpp']:
  if not(w/f).exists():raise SystemExit('First run run_validation.py and run_aes_validation.py in this work directory')
 tests=[]
 def run(cmd,label=None):
  result=subprocess.run(list(map(str,cmd)),capture_output=True,text=True,check=True)
  if label:
   tests.append({'test':label,'result':result.stdout.strip()});print(result.stdout,end='');(w/(label+'.stderr')).write_text(result.stderr)
 run([a.cmake,'-S',t,'-B',b,'-DCMAKE_BUILD_TYPE=Release','-DDMR_BUILD_STREAM_JNI='+('ON' if a.core_jar else 'OFF')]);run([a.cmake,'--build',b,'--target','dmr_calls_test',*(['sdr_dmr'] if a.core_jar else []),'-j2'])
 common=['g++','-std=c++17','-O2','-UNDEBUG','-ffunction-sections','-fdata-sections','-Wl,--gc-sections','-I'+str(m),'-I'+str(w/'include')]
 run(common+['-I'+str(ROOT/'native/dmr'),'-I'+str(ROOT/'native/vendor/dsdcc-dmr'),'-I'+str(ROOT/'native/vendor/mbelib'),t/'calls_oracle_test.cpp',m/'RS129.cpp',b/'dmr/libzare_dmr.a',b/'dmr/libzare_dmr_aes.a','-lm','-o',w/'calls-oracle'])
 run([w/'calls-oracle'],'calls-oracle');run([b/'dmr_calls_test',w/'aes.dis'],'calls-lifecycle')
 for name,key,state in [('unsupported',7,3),('wrong-fid',7,3),('aes',-1,1),('aes',8,2),('aes',7,4),('lost-sync',7,5)]:
  run([b/'dmr_calls_test','--status',w/(name+'.dis'),key,state],'status-'+name+'-'+str(key))
 names=['RS129','BPTC19696','DMREmbeddedData','DMRLC','DMREMB','DMRSlotType','QR1676','Golay2087','Golay24128','Hamming','CRC','Utils']
 run(common+[t/'generate_aes_fixture.cpp',*[m/(x+'.cpp') for x in names],'-lcrypto','-o',w/'generate-call-fixture'])
 fixtures=[]
 for mode in ['aes-term','clear-term','bad-term','wrong-term']:
  f=w/(mode+'.dis');run([w/'generate-call-fixture',f,mode,w/'aes-reference.ambe.csv'])
  fixtures.append({'file':f.name,'sha256':hashlib.sha256(f.read_bytes()).hexdigest()})
  run([b/'dmr_calls_test',f,'0' if mode=='clear-term' else '1','2' if mode in ['aes-term','clear-term'] else '0'],mode)
 if a.core_jar:
  if not a.kotlin_stdlib:raise SystemExit('--kotlin-stdlib required with --core-jar')
  jdk=Path(os.environ['JAVA_HOME']);cp=os.pathsep.join(map(str,[a.core_jar.resolve(),a.kotlin_stdlib.resolve()]))
  run([jdk/'bin/javac','-cp',cp,'-d',b,t/'CallEventsJniCheck.java'])
  run([jdk/'bin/java','-Xmx1g','-Djava.library.path='+str(b),'-cp',str(b)+os.pathsep+cp,'CallEventsJniCheck',w/'aes.cu8'],'calls-jni')
  iq2=w/'events-aes-2048.cu8';modulate(w/'aes.dis',iq2,2048000,100000)
  run([jdk/'bin/java','-Xmx1g','-Djava.library.path='+str(b),'-cp',str(b)+os.pathsep+cp,'CallEventsJniCheck',iq2,'2048000'],'calls-jni-2048')
 (w/'CALL_EVENTS_RESULT.json').write_text(json.dumps({'scope':'Host only; generated/remodulated signals, no phone or RF event acceptance','fixtures':fixtures,'tests':tests},indent=2)+'\n')
if __name__=='__main__':main()
