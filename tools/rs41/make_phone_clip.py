#!/usr/bin/env python3
"""Wrap unchanged synthetic RS41 fixture in Zare's big-endian ASDRIQ02 container.
The ZIP is a test-only deliverable; never add it to APK assets.
"""
from pathlib import Path
import argparse, struct, zipfile, hashlib, json
root=Path(__file__).resolve().parents[2]
p=argparse.ArgumentParser();p.add_argument('output',type=Path);args=p.parse_args()
fixture=root/'core/src/test/resources/decoders/rs41'
payload=(fixture/'impaired-1024000.cu8').read_bytes()
provenance=json.loads((fixture/'PROVENANCE.json').read_text())
expected=next(x['sha256'] for x in provenance['files'] if x['file']=='impaired-1024000.cu8')
assert hashlib.sha256(payload).hexdigest()==expected
header=struct.pack('>8siqiqq?iiii?i?i',b'ASDRIQ02',1024000,402000000,-1,0,len(payload)//2,True,1,12500,10000,2800,False,-50,True,0)
assert len(header)==67
with zipfile.ZipFile(args.output,'w',zipfile.ZIP_DEFLATED) as z:
 z.writestr('RS41-synthetic-impaired-402MHz.iq',header+payload)
 z.writestr('README.txt','''RS41 synthetic phone correctness clip (not a live reception or CPU benchmark).
Unzip, then Library > menu > Import IQ in Zare. Enable RS41 at the recorded
402 MHz / 1.024 MS/s, clear RS41 history, and replay once.
Expect two validated frames (standard and extended). Their payload coordinates
come from published reference frames and are not current sonde positions.
The clip lasts about 2.06 seconds. It checks frame reception and replay EOF.
For live reception, RS41 follows the tuned center and actual IQ sample rate.
UTC=0 is an artificial fixture epoch. The simulated flag is set.
IQ payload is unchanged impaired-1024000.cu8 from Zare's RS41 fixtures.
See expected.tsv, PROVENANCE.json, NOTICE.md and GPL-3.0.txt in this ZIP.
Full reproduction tooling and pinned upstream source are included in the
matching Zare source ZIP under tools/rs41/. Do not package this clip in an APK.
''')
 for source,dest in [(fixture/'impaired-1024000.oracle.tsv','expected.tsv'),(fixture/'PROVENANCE.json','PROVENANCE.json'),(root/'tools/rs41/NOTICE.md','NOTICE.md'),(root/'tools/rs41/vendor/RS-GPL3.txt','GPL-3.0.txt')]:z.write(source,dest)
print(args.output)
