#!/usr/bin/env python3
"""Source-only AES128 regression after run_aes_validation.py. No APK or phone execution.
Uses external pinned MMDVM + OpenSSL, and generated/remodulated signals, not RF.
"""
import argparse,hashlib,json,os,subprocess
from pathlib import Path
from run_handheld_validation import modulate
ROOT=Path(__file__).resolve().parents[2]
def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('--work',type=Path,required=True);p.add_argument('--cmake',default='cmake');p.add_argument('--core-jar',type=Path);p.add_argument('--kotlin-stdlib',type=Path);a=p.parse_args();w=a.work.resolve();b=w/'aes-build';t=ROOT/'tools/dmr'
 if w.is_relative_to(ROOT):raise SystemExit('Work must be outside source')
 if not(w/'generate-aes').exists():raise SystemExit('First run run_aes_validation.py with this source and work directory')
 tests=[];fixtures=[]
 def run(cmd,label=None):
  r=subprocess.run(list(map(str,cmd)),capture_output=True,text=True,check=True)
  if label:
   print(r.stdout,end='');tests.append({'case':label,'result':r.stdout.strip()});(w/(label+'.stderr')).write_text(r.stderr)
 def fixture(mode):
  f=w/(mode+'.dis');run([w/'generate-aes',f,mode,w/'aes-reference.ambe.csv']);fixtures.append({'file':f.name,'sha256':hashlib.sha256(f.read_bytes()).hexdigest()});return f
 run([a.cmake,'-S',t,'-B',b,'-DCMAKE_BUILD_TYPE=Release','-DDMR_BUILD_STREAM_JNI='+('ON' if a.core_jar else 'OFF')]);run([a.cmake,'--build',b,'-j2'])
 modes=['aes128','aes128-clear-flags','aes128-wrong-id','aes128-wrong-target','aes128-wrong-fid','aes128-bad-crc','aes128-bad-fec','aes128-missing','aes128-lost-sync','aes128-lost-sync-clear-flags','aes128-mobile']
 for mode in modes:fixture(mode)
 run([b/'dmr_aes_test',w/'aes128.dis','aes',w/'clear.dis','0x24'],'aes128-repeater')
 run([b/'dmr_aes_test',w/'aes128-clear-flags.dis','pi-clear-flags',w/'clear.dis','0x24'],'aes128-pi-over-clear')
 for mode in modes[2:8]:run([b/'dmr_aes_test',w/(mode+'.dis'),'muted','-','0x24'],mode)
 for mode in modes[8:10]:run([b/'dmr_aes_test',w/(mode+'.dis'),'lost-sync','-','0x24'],mode)
 run([b/'dmr_aes_test',w/'aes128-mobile.dis','mobile-observe',w/'mobile-clear.dis','0x24'],'aes128-mobile-measurement')
 run([b/'dmr_aes_test',w/'aes128.dis','muted','-','0x25'],'aes128-with-aes256-key')
 run([b/'dmr_aes_test',w/'aes.dis','muted','-','0x24'],'aes256-with-aes128-key')
 if a.core_jar:
  if not a.kotlin_stdlib:raise SystemExit('--kotlin-stdlib required')
  jdk=Path(os.environ['JAVA_HOME']);cp=os.pathsep.join(map(str,[a.core_jar.resolve(),a.kotlin_stdlib.resolve()]));jcp=str(b)+os.pathsep+cp
  run([jdk/'bin/javac','-cp',cp,'-d',b,t/'CallEventsJniCheck.java',t/'Aes128JniGates.java',t/'AesJniCheck.java'])
  for rate in [1024000,2048000]:
   iq=w/('aes128-'+str(rate)+'.cu8');modulate(w/'aes128.dis',iq,rate,100000)
   fixtures.append({'file':iq.name,'sha256':hashlib.sha256(iq.read_bytes()).hexdigest(),'kind':'Generated/remodulated, not RF'})
   run([jdk/'bin/java','-Xmx1g','-Djava.library.path='+str(b),'-cp',jcp,'CallEventsJniCheck',iq,rate,'0x24'],'aes128-jni-'+str(rate))
  run([jdk/'bin/java','-Xmx1g','-Djava.library.path='+str(b),'-cp',jcp,'Aes128JniGates',w/'aes128-1024000.cu8'],'aes128-jni-gates')
  iq=w/'aes256-regression.cu8';modulate(w/'aes.dis',iq,1024000,100000)
  run([jdk/'bin/java','-Djava.library.path='+str(b),'-cp',jcp,'AesJniCheck',iq],'aes256-legacy-jni')
 (w/'AES128_RESULT.json').write_text(json.dumps({'scope':'Host only. Independent generated/remodulated fixtures, no AES128 encrypted RF or phone testing.','fixtures':fixtures,'tests':tests},indent=2)+'\n')
if __name__=='__main__':main()
