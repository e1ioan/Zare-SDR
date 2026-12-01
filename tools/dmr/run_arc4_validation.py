#!/usr/bin/env python3
"""Source-only DMRA ARC4 checks after run_aes_validation.py, same external --work.
OpenSSL3 legacy provider is test-only. No APK/phone execution or RF acceptance.
"""
import argparse, hashlib, json, os, subprocess
from pathlib import Path
from run_handheld_validation import modulate
ROOT=Path(__file__).resolve().parents[2]
def main():
 p=argparse.ArgumentParser(description=__doc__)
 p.add_argument('--work',type=Path,required=True);p.add_argument('--cmake',default='cmake');p.add_argument('--core-jar',type=Path);p.add_argument('--kotlin-stdlib',type=Path)
 a=p.parse_args();w=a.work.resolve();b=w/'arc4-build';t=ROOT/'tools/dmr';m=w/'mmdvm_oracle'
 if w.is_relative_to(ROOT):raise SystemExit('Work must be outside source')
 if not(w/'aes-reference.ambe.csv').exists():raise SystemExit('First run run_validation.py --download and run_aes_validation.py with this work')
 results=[];fixtures=[]
 def run(cmd,label=None):
  result=subprocess.run(list(map(str,cmd)),capture_output=True,text=True)
  if label:
   (w/(label+'.stderr')).write_text(result.stderr)
   print(result.stdout,end='',flush=True)
  result.check_returncode()
  if label:results.append({'case':label,'result':result.stdout.strip()})
 run([a.cmake,'-S',t,'-B',b,'-DCMAKE_BUILD_TYPE=Release','-DDMR_BUILD_STREAM_JNI='+('ON' if a.core_jar else 'OFF')])
 run([a.cmake,'--build',b,'-j2'])
 common=['g++','-std=c++17','-O2','-UNDEBUG','-ffunction-sections','-fdata-sections','-Wl,--gc-sections','-I'+str(m),'-I'+str(w/'include')]
 names=['RS129','BPTC19696','DMREmbeddedData','DMRLC','DMREMB','DMRSlotType','QR1676','Golay2087','Golay24128','Hamming','CRC','Utils']
 run(common+[t/'generate_aes_fixture.cpp',*[m/(x+'.cpp') for x in names],'-lcrypto','-o',w/'generate-arc4'])
 run(['g++','-std=c++17','-O2','-UNDEBUG','-I'+str(ROOT/'native/dmr'),t/'arc4_oracle_test.cpp',b/'dmr/libzare_dmr.a',b/'dmr/libzare_dmr_aes.a','-lcrypto','-lm','-o',w/'arc4-oracle'])
 run([w/'arc4-oracle'],'arc4-primitive-profile')
 modes=['arc4','arc4-clear-flags','arc4-wrong-id','arc4-wrong-target','arc4-wrong-fid','arc4-bad-crc','arc4-bad-fec','arc4-missing','arc4-lost-sync','arc4-lost-sync-clear-flags','arc4-mobile','arc4-silence','clear-silence']
 for mode in modes:
  f=w/(mode+'.dis');run([w/'generate-arc4',f,mode,w/'aes-reference.ambe.csv']);fixtures.append({'file':f.name,'sha256':hashlib.sha256(f.read_bytes()).hexdigest()})
 run([b/'dmr_calls_test','--algorithm','0x21',w/'arc4.dis'],'arc4-call-lifecycle')
 for name,ref in [('arc4','clear'),('arc4-clear-flags','clear'),('arc4-silence','clear-silence')]:
  run([b/'dmr_aes_test',w/(name+'.dis'),'pi-clear-flags' if name=='arc4-clear-flags' else 'aes',w/(ref+'.dis'),'0x21'],name+'-speech')
 for mode in modes[2:8]:run([b/'dmr_aes_test',w/(mode+'.dis'),'muted','-','0x21'],mode)
 for mode in modes[8:10]:run([b/'dmr_aes_test',w/(mode+'.dis'),'lost-sync','-','0x21'],mode)
 run([b/'dmr_aes_test',w/'arc4-mobile.dis','mobile-observe',w/'mobile-clear.dis','0x21'],'arc4-mobile-measurement')
 for algorithm in ['0x24','0x25']:run([b/'dmr_aes_test',w/'arc4.dis','muted','-',algorithm],'arc4-wrong-algorithm-'+algorithm)
 run([b/'dmr_aes_test',w/'aes.dis','muted','-','0x21'],'aes256-with-arc4-key')
 if a.core_jar:
  if not a.kotlin_stdlib:raise SystemExit('--kotlin-stdlib required')
  jdk=Path(os.environ['JAVA_HOME']);cp=os.pathsep.join(map(str,[a.core_jar.resolve(),a.kotlin_stdlib.resolve()]));jcp=str(b)+os.pathsep+cp
  run([jdk/'bin/javac','-cp',cp,'-d',b,t/'CallEventsJniCheck.java',t/'Arc4JniGates.java'])
  for rate in [1024000,2048000]:
   iq=w/('arc4-'+str(rate)+'.cu8');modulate(w/'arc4.dis',iq,rate,100000)
   fixtures.append({'file':iq.name,'sha256':hashlib.sha256(iq.read_bytes()).hexdigest(),'kind':'Generated/remodulated, not RF'})
   run([jdk/'bin/java','-Xmx1g','-Djava.library.path='+str(b),'-cp',jcp,'CallEventsJniCheck',iq,rate,'0x21'],'arc4-jni-'+str(rate))
  run([jdk/'bin/java','-Xmx1g','-Djava.library.path='+str(b),'-cp',jcp,'Arc4JniGates',w/'arc4-1024000.cu8'],'arc4-jni-gates')
 (w/'ARC4_RESULT.json').write_text(json.dumps({'scope':'Host only; independent OpenSSL/MMDVM generated and remodulated signals, not encrypted RF or phone validation.','fixtures':fixtures,'tests':results},indent=2)+'\n')
if __name__=='__main__':main()
