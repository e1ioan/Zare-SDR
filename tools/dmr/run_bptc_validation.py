#!/usr/bin/env python3
"""Independent MMDVM-encoded BPTC correction radius test; no app/recording output."""
import argparse,json,subprocess,os
from pathlib import Path
r=Path(__file__).resolve().parents[2]
p=argparse.ArgumentParser(description=__doc__);p.add_argument('--work',type=Path,required=True);p.add_argument('--sanitize',action='store_true');a=p.parse_args();w=a.work.resolve()
if w.is_relative_to(r):raise SystemExit('Use external work directory')
m=w/'mmdvm_oracle';out=w/('bptc-sanitized' if a.sanitize else 'bptc-oracle')
flags=['-fsanitize=address,undefined','-fno-omit-frame-pointer'] if a.sanitize else []
subprocess.run(['g++','-std=c++17','-O2','-UNDEBUG',*flags,'-I'+str(r/'native/dmr'),'-I'+str(r/'native/vendor/dsdcc-dmr'),'-I'+str(m),str(r/'tools/dmr/bptc_oracle_test.cpp'),str(m/'Hamming.cpp'),str(r/'native/vendor/dsdcc-dmr/fec.cpp'),'-o',str(out)],check=True)
result=subprocess.run([str(out)],capture_output=True,text=True,check=True)
expected='PASS independent row words=2048; exhaustive <=3-bit patterns=349633; four-bit rejects=10104'
assert result.stdout.strip()==expected,result.stdout
print(result.stdout,end='')
(w/('BPTC_SANITIZER_RESULT.json' if a.sanitize else 'BPTC_RESULT.json')).write_text(json.dumps(dict(scope='Host test only; independent MMDVM row encoder',sanitizers=a.sanitize,asanOptions=os.environ.get('ASAN_OPTIONS',''),result=expected),indent=2)+'\n')
