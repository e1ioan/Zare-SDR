#!/usr/bin/env python3
"""Run outside-source artifacts. Requires g++, and an exact extracted .72 reference tree."""
from pathlib import Path
import argparse,subprocess,json,os
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--reference',type=Path,required=True)
p.add_argument('--work',type=Path,required=True)
p.add_argument('--leaks',action='store_true',help='Try LeakSanitizer once on a supported host')
p.add_argument('--benchmark',action='store_true',help='Run in isolation, without concurrent builds')
a=p.parse_args();root=Path(__file__).resolve().parents[2];w=a.work.resolve();ref=a.reference.resolve()
if w.is_relative_to(root):p.error('work must be outside source')
w.mkdir(parents=True,exist_ok=True);results=[]
def run(label,args,env=None):
 with (w/(label+'.log')).open('w') as log:
  log.write('COMMAND '+json.dumps(list(map(str,args)))+'\n');log.flush()
  r=subprocess.run(list(map(str,args)),stdout=log,stderr=subprocess.STDOUT,env=env)
 results.append(dict(case=label,command=list(map(str,args)),exit=r.returncode))
 (w/'RESULTS.json').write_text(json.dumps(results,indent=2)+'\n')
 print(label,r.returncode,flush=True)
 return r.returncode
flags=['g++','-std=c++17','-O3','-ffp-contract=off','-Wall','-Wextra','-Werror']
test=root/'tools/rate_conversion/converter_test.cpp'
if run('converter-build',flags+[test,'-o',w/'converter']):raise SystemExit(1)
if run('converter',[w/'converter']):raise SystemExit(1)
if a.benchmark:run('costs',[w/'converter','--benchmark'])
for label,tree in [('baseline',ref),('migrated',root)]:
 if run(label+'-build',flags+['-Wno-maybe-uninitialized','-I'+str(tree/'app/src/main/cpp'),'-I'+str(tree/'native/dmr'),root/'tools/rate_conversion/compatibility.cpp',tree/'native/dmr/dmr_iq_frontend.cpp','-o',w/label]):raise SystemExit(1)
 if run(label,[w/label,w/(label+'.bin')]):raise SystemExit(1)
if a.benchmark:
 for label,tree in [('baseline',ref),('migrated',root)]:
  if run(label+'-cost-build',flags+['-Wno-maybe-uninitialized','-I'+str(tree/'app/src/main/cpp'),'-I'+str(tree/'native/dmr'),root/'tools/rate_conversion/consumer_benchmark.cpp',tree/'native/dmr/dmr_iq_frontend.cpp','-o',w/(label+'-cost')]):raise SystemExit(1)
  run(label+'-cost',[w/(label+'-cost')])
if run('exact-compatibility',['cmp',w/'baseline.bin',w/'migrated.bin']):raise SystemExit(1)
if run('sanitizer-build',flags+['-O1','-g','-fno-pie','-no-pie','-fsanitize=address,undefined','-fno-sanitize-recover=all',test,'-o',w/'asan']):raise SystemExit(1)
if a.leaks:run('asan-ubsan-leaks',[w/'asan'],dict(os.environ,ASAN_OPTIONS='detect_leaks=1'))

run('asan-ubsan',[w/'asan'],dict(os.environ,ASAN_OPTIONS='detect_leaks=0'))

raise SystemExit(int(any(row['exit'] for row in results)))
