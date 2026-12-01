from pathlib import Path
import subprocess,json
import argparse
parser=argparse.ArgumentParser(description="Exact .79 parity and property-based extension policy checks")
parser.add_argument('--reference',type=Path,required=True)
parser.add_argument('--work',type=Path,required=True)
args=parser.parse_args()
r=Path(__file__).resolve().parents[2];b=args.reference.resolve();o=args.work.resolve()
if o.is_relative_to(r):parser.error('work must be outside source')
o.mkdir(parents=True,exist_ok=True);rows=[]
def run(label,args):
 with (o/(label+'.log')).open('w') as f:
  f.write('COMMAND '+json.dumps(list(map(str,args)))+'\n');f.flush();p=subprocess.run(list(map(str,args)),stdout=f,stderr=subprocess.STDOUT)
 rows.append({'case':label,'exit':p.returncode,'command':list(map(str,args))});(o/'policy-results.json').write_text(json.dumps(rows,indent=2));print(label,p.returncode,flush=True)
 if p.returncode:raise SystemExit(1)
flags=['g++','-std=c++17','-O3','-ffp-contract=off','-Wall','-Wextra','-Werror','-Wno-maybe-uninitialized']
for tag,tree in [('before',b),('after',r)]:
 run(tag+'-policy-build',flags+['-I'+str(tree/'app/src/main/cpp'),r/'tools/rate_conversion/rate_policy_test.cpp','-o',o/(tag+'-policy')]);run(tag+'-policy',[o/(tag+'-policy'),o/(tag+'-policy.bin')])
 run(tag+'-acars-build',flags+['-I'+str(tree/'app/src/main/cpp'),r/'tools/rate_conversion/acars_test.cpp','-o',o/(tag+'-acars')]);run(tag+'-acars',[o/(tag+'-acars'),'--dump',o/(tag+'-acars.bin')])
run('all-five-exact-parity',['cmp',o/'before-policy.bin',o/'after-policy.bin'])
run('acars-exact-parity',['cmp',o/'before-acars.bin',o/'after-acars.bin'])
run('extension-build',flags+['-DEXTENDED_REGISTRY','-I'+str(r/'app/src/main/cpp'),r/'tools/rate_conversion/rate_policy_test.cpp','-o',o/'extension'])
run('extension',[o/'extension',o/'extension.bin'])
run('extension-sanitizer-build',flags+['-O1','-g','-fno-pie','-no-pie','-fsanitize=address,undefined','-fno-sanitize-recover=all','-DEXTENDED_REGISTRY','-I'+str(r/'app/src/main/cpp'),r/'tools/rate_conversion/rate_policy_test.cpp','-o',o/'extension-asan'])
import os
with (o/'extension-asan.log').open('w') as f:
 p=subprocess.run([o/'extension-asan',o/'extension-asan.bin'],stdout=f,stderr=subprocess.STDOUT,env={**os.environ,'ASAN_OPTIONS':'detect_leaks=0'})
print('extension-asan',p.returncode,flush=True);assert p.returncode==0
