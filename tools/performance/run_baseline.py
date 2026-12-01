#!/usr/bin/env python3
"""Sequential host replay/worker baselines. Android performance is NOT measured."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]

def fingerprint():
    digest = hashlib.sha256()
    for parent in ('core/src/main','app/src/main/cpp','tools/acars','tools/adsb'):
        for path in sorted((ROOT/parent).rglob('*')):
            if path.is_file() and path.suffix in {'.kt','.java','.cpp','.h','.py'}:
                digest.update(path.relative_to(ROOT).as_posix().encode()+b'\0'+path.read_bytes())
    return digest.hexdigest()

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--acars-deps', type=Path)
    args = parser.parse_args()
    if args.output.exists() and any(args.output.iterdir()):
        raise SystemExit('Choose a new or empty output directory; baseline evidence is not overwritten.')
    args.output.mkdir(parents=True,exist_ok=True)
    report = {'schema':1,'scope':'host JVM and stubbed AAudio only; not Android/USB/RF',
              'utc':datetime.now(timezone.utc).isoformat(),'platform':platform.platform(),
              'machine':platform.machine(),'python':platform.python_version(),
              'java':subprocess.check_output(['java','-version'],stderr=subprocess.STDOUT,text=True).strip(),
              'sourceFingerprintSha256':fingerprint(),
              'fixtureHashes':{p.relative_to(ROOT).as_posix():hashlib.sha256(p.read_bytes()).hexdigest() for area in ('acars','adsb') for p in sorted((ROOT/'core/src/test/resources/decoders'/area).rglob('*')) if p.is_file()},'runs':[]}
    acars = [sys.executable,'tools/acars/run_tests.py','--iq-bench','--compare-035']
    if args.acars_deps:
        acars += ['--deps',str(args.acars_deps.resolve())]
    jobs = [('acars',acars,{}),('adsb',[sys.executable,'tools/adsb/run_tests.py'],{'ADSB_BENCHMARK':'1','ADSB_WORKER_BENCHMARK':'1'}),
            ('adsb-comparison',[sys.executable,'tools/adsb/compare_engines.py'],{}),
            ('audio-routes',[sys.executable,'tools/test_audio_routes.py'],{}),
            ('pcm-tap',[sys.executable,'tools/test_pcm_tap.py'],{})]
    for name,command,extra in jobs:
        print('Running '+name,flush=True)
        env = dict(os.environ,**extra)
        with (args.output/(name+'.log')).open('w') as stream:
            status = subprocess.run(command,cwd=ROOT,env=env,stdout=stream,stderr=subprocess.STDOUT).returncode
        log = (args.output/(name+'.log')).read_text()
        metrics = []
        for line in log.splitlines():
            if line.startswith('{'):
                metrics.append(json.loads(line))
            elif line.startswith(('IQ_BENCH ','COMPARE_035 ','ADSB_WORKER ')):
                metrics.append({'raw':line})
        report['runs'].append({'name':name,'command':command,'environmentOverrides':extra,'exitCode':status,
                              'logSha256':hashlib.sha256(log.encode()).hexdigest(),'metrics':metrics})
        (args.output/'baseline.json').write_text(json.dumps(report,indent=2)+'\n')
        if status:
            raise SystemExit(name+' failed; see retained log')
    print('PASS: baseline and audio checks; evidence in '+str(args.output))

if __name__ == '__main__':
    main()
