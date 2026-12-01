#!/usr/bin/env python3
"""External independently encoded BS/MS/direct LC parity/color-boundary regression.
Requires run_validation.py --download in this same EXTERNAL --work directory.
No recordings distributed, Android runtime or APK tasks.
"""
from pathlib import Path
import argparse,subprocess,json,hashlib
ROOT=Path(__file__).resolve().parents[2]
def run(cmd,**kw):return subprocess.run([str(x) for x in cmd],check=True,**kw)
def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('--work',required=True,type=Path);p.add_argument('--cmake',default='cmake');a=p.parse_args();w=a.work.resolve()
 if w.is_relative_to(ROOT):raise SystemExit('Work must be outside source')
 b=w/'mobile-integrity-build';m=w/'mmdvm_oracle'
 run([a.cmake,'-S',ROOT/'tools/dmr','-B',b,'-DCMAKE_BUILD_TYPE=Release']);run([a.cmake,'--build',b,'-j2'])
 names=['DMREmbeddedData','DMRLC','DMREMB','QR1676','Hamming','CRC','Utils','DMRSlotType','Golay2087']
 g=w/'generate-integrity';run(['g++','-std=c++17','-O2','-ffunction-sections','-fdata-sections','-Wl,--gc-sections','-I'+str(m),'-I'+str(w/'include'),ROOT/'tools/dmr/generate_protocol_fixture.cpp',*[m/(n+'.cpp') for n in names],'-o',g])
 rows=[]
 for form in ['handheld-ms','handheld-direct-slot1','handheld-direct-slot2','repeater']:
  for case in ['parity1','parity2','parity3','parity4','parity-row2','parity-row3','parity-rowmix3','parity-mixed','parity-badcrc','color-jump']+['parity-col-'+str(n) for n in range(16)]:
   mode=form+'-'+case;f=w/(mode+'.dis');run([g,f,mode])
   r=run([b/'dmr_handheld_test',f,mode,'-',w/(mode+'-out')],capture_output=True,text=True)
   print(r.stdout,end='');rows.append(dict(mode=mode,sha256=hashlib.sha256(f.read_bytes()).hexdigest(),result=r.stdout.strip()))
 for form in ['handheld-ms','handheld-direct-slot1','handheld-direct-slot2','repeater']:
  for privacy in ['protected','pi-only','so-only']:
   for pattern in ['parity1','parity3','parity-rowmix3']:
    mode=form+'-'+privacy+'-'+pattern;f=w/(mode+'.dis');run([g,f,mode])
    for bypass in [False,True]:
     r=run([b/'dmr_handheld_test',f,mode,'-',w/(mode+('-bypass' if bypass else '-muted'))]+(['--ignore-privacy'] if bypass else []),capture_output=True,text=True)
     print(r.stdout,end='');rows.append(dict(mode=mode,bypass=bypass,sha256=hashlib.sha256(f.read_bytes()).hexdigest(),result=r.stdout.strip()))
 # Motorola FLCO0 only: no generic vendor or protected-LC acceptance.
 for suffix in ['', '-protected','-pi-only','-so-only','-unknown-fid','-unknown-opcode','-unknown-pf','-parity-badcrc']:
  mode='repeater-motorola'+suffix;f=w/(mode+'.dis');run([g,f,mode])
  for bypass in [False,True]:
   r=run([b/'dmr_handheld_test',f,mode,'-',w/(mode+('-bypass' if bypass else '-normal'))]+(['--ignore-privacy'] if bypass else []),capture_output=True,text=True)
   print(r.stdout,end='');rows.append(dict(mode=mode,bypass=bypass,sha256=hashlib.sha256(f.read_bytes()).hexdigest(),result=r.stdout.strip()))
 report=dict(scope='Host, independently MMDVM-encoded LC with known bit errors and color changes; not phone/RF acceptance.',cases=rows)
 (w/'MOBILE_INTEGRITY_RESULT.json').write_text(json.dumps(report,indent=2)+'\n')
if __name__=='__main__':main()
