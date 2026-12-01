#!/usr/bin/env python3
"""Source-only AES validation. All oracle checkouts, recordings and derived IQ stay external.
Requires run_validation.py --download in --work, OpenSSL development headers/libcrypto,
NumPy, g++, CMake >=3.22. Optional --core-jar and --kotlin-stdlib run production JNI.
"""
import argparse, hashlib, json, os, subprocess
from pathlib import Path
from run_handheld_validation import modulate
from run_validation import checkout
ROOT=Path(__file__).resolve().parents[2]
def run(cmd,**kw):return subprocess.run(list(map(str,cmd)),check=True,**kw)
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('--work',type=Path,required=True);p.add_argument('--cmake',default='cmake');p.add_argument('--core-jar',type=Path);p.add_argument('--kotlin-stdlib',type=Path);a=p.parse_args();w=a.work.resolve()
 if w.is_relative_to(ROOT):raise SystemExit('Work must be outside source')
 pin=json.loads((ROOT/'tools/dmr/PINNED.json').read_text())
 for entry in pin['files']:
  if sha(ROOT/entry['path'])!=entry['sha256']:raise SystemExit('Vendor checksum mismatch: '+entry['path'])
 # Explicit --download belongs to the prerequisite run_validation command.
 if not (w/'mmdvm_oracle/.git').exists() or not (w/'dmr_it_8.dis').exists():raise SystemExit('First run run_validation.py --download with the same --work')
 m=checkout('mmdvm_oracle',w);b=w/'aes-build';t=ROOT/'tools/dmr'
 run([a.cmake,'-S',t,'-B',b,'-DCMAKE_BUILD_TYPE=Release','-DDMR_BUILD_STREAM_JNI='+('ON' if a.core_jar else 'OFF')]);run([a.cmake,'--build',b,'-j2'])
 run([b/'dmr_probe',w/'dmr_it_8.dis',w/'aes-reference'],stdout=subprocess.DEVNULL)
 names=['RS129','BPTC19696','DMREmbeddedData','DMRLC','DMREMB','DMRSlotType','QR1676','Golay2087','Golay24128','Hamming','CRC','Utils']
 common=['g++','-std=c++17','-O2','-UNDEBUG','-ffunction-sections','-fdata-sections','-Wl,--gc-sections','-I'+str(m),'-I'+str(w/'include')]
 run(common+[t/'generate_aes_fixture.cpp',*[m/(x+'.cpp') for x in names],'-lcrypto','-o',w/'generate-aes'])
 run(common+['-I'+str(ROOT/'native/dmr'),t/'aes_data_oracle_test.cpp',*[m/(x+'.cpp') for x in ['BPTC19696','Hamming','CRC','Utils']],b/'dmr/libzare_dmr.a',b/'dmr/libzare_dmr_aes.a','-lm','-o',w/'aes-data-oracle'])
 reports=[]
 def result(cmd,label):
  r=run(cmd,capture_output=True,text=True);print(r.stdout,end='');reports.append({'case':label,'result':r.stdout.strip()});(w/('aes-'+label+'.stderr')).write_text(r.stderr)
 result([w/'aes-data-oracle'],'data')
 modes=['aes','clear','wrong-id','wrong-target','unsupported','wrong-fid','bad-crc','bad-fec','missing','mobile','mobile-clear','lost-sync','clear-flags','unsupported-clear-flags','wrong-fid-clear-flags','wrong-target-clear-flags','lost-sync-clear-flags']
 fixtures=[]
 for mode in modes:
  f=w/(mode+'.dis');run([w/'generate-aes',f,mode,w/'aes-reference.ambe.csv']);fixtures.append({'name':f.name,'sha256':sha(f)})
 result([b/'dmr_aes_test',w/'aes.dis','aes',w/'clear.dis'],'repeater')
 for mode in modes[2:9]:result([b/'dmr_aes_test',w/(mode+'.dis'),'muted'],mode)
 result([b/'dmr_aes_test',w/'clear-flags.dis','pi-clear-flags',w/'clear.dis'],'pi-over-clear-flags')
 for mode in ['unsupported-clear-flags','wrong-fid-clear-flags','wrong-target-clear-flags']:result([b/'dmr_aes_test',w/(mode+'.dis'),'muted'],mode)
 for mode in ['lost-sync','lost-sync-clear-flags']:result([b/'dmr_aes_test',w/(mode+'.dis'),'lost-sync'],mode)
 result([b/'dmr_aes_test',w/'mobile.dis','mobile-observe',w/'mobile-clear.dis'],'handheld-measurement')
 if a.core_jar:
  if not a.kotlin_stdlib:raise SystemExit('--kotlin-stdlib required with --core-jar')
  jdk=Path(os.environ['JAVA_HOME']);cp=os.pathsep.join(map(str,[a.core_jar.resolve(),a.kotlin_stdlib.resolve()]))
  iq=w/'aes.cu8';modulate(w/'aes.dis',iq,1024000,100000);fixtures.append({'name':iq.name,'sha256':sha(iq),'kind':'Generated/remodulated, not RF'})
  run([jdk/'bin/javac','-cp',cp,'-d',b,t/'AesJniCheck.java'])
  result([jdk/'bin/java','-Djava.library.path='+str(b),'-cp',str(b)+os.pathsep+cp,'AesJniCheck',iq],'jni')
 (w/'AES_RESULT.json').write_text(json.dumps({'scope':'Host only. Generated/independently encoded and remodulated signals. No encrypted RF/phone validation.', 'handheldSpeechAcceptance':False,'referenceSha256':pin['fixture']['sha256'],'fixtures':fixtures,'tests':reports},indent=2)+'\n')
if __name__=='__main__':main()
