#!/usr/bin/env python3
"""Independent MMDVM-encoded auxiliary LC fixtures; no APKs, RF or speech qualification."""
import argparse,hashlib,json,subprocess
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--work',type=Path,required=True);p.add_argument('--cmake',default='cmake');a=p.parse_args()
w=a.work.resolve()
if w.is_relative_to(ROOT):raise SystemExit('Work must be outside source')
m=w/'mmdvm_oracle'
if not (m/'DMREmbeddedData.cpp').exists():raise SystemExit('First run run_validation.py --download in this work directory for pinned oracles.')
def run(cmd,**kwargs):return subprocess.run([str(x) for x in cmd],check=True,**kwargs)
run([a.cmake,'-S',ROOT/'tools/dmr','-B',w/'aux-build','-DCMAKE_BUILD_TYPE=Release'])
run([a.cmake,'--build',w/'aux-build','--target','dmr_aux_test','-j2'])
names=['DMREmbeddedData','DMRLC','DMREMB','QR1676','Hamming','CRC','Utils','DMRSlotType','Golay2087']
run(['g++','-std=c++17','-O2','-ffunction-sections','-fdata-sections','-Wl,--gc-sections','-I'+str(m),'-I'+str(w/'include'),ROOT/'tools/dmr/generate_protocol_fixture.cpp',*[m/(x+'.cpp') for x in names],'-o',w/'generate-aux'])
results=[]
for mode in ['aux-periodic','aux-orphan','aux-expire','aux-protected','aux-transition','aux-corrupt','aux-header']:
    f=w/(mode+'.dis');run([w/'generate-aux',f,mode])
    expected=json.loads((ROOT/'tools/dmr/PINNED.json').read_text())['auxiliary_fixture_sha256'][mode]
    if hashlib.sha256(f.read_bytes()).hexdigest()!=expected:raise RuntimeError('Generated fixture checksum changed: '+mode)
    r=run([w/'aux-build/dmr_aux_test',f,mode],capture_output=True,text=True)
    print(r.stdout,end='');results.append({'mode':mode,'sha256':hashlib.sha256(f.read_bytes()).hexdigest(),'result':r.stdout.strip()})
for args in [['aux-protected','0','--ignore-privacy'],['aux-periodic','50000'],['aux-periodic','50000','--reset']]:
    r=run([w/'aux-build/dmr_aux_test',w/(args[0]+'.dis'),*args],capture_output=True,text=True)
    print(r.stdout,end='');results.append({'case':args,'result':r.stdout.strip()})
(w/'AUX_RESULT.json').write_text(json.dumps({'scope':'Generated silence/marker and host protocol evidence only; no phone/RF acceptance','tests':results},indent=2)+'\n')
