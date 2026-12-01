#!/usr/bin/env python3
"""Wrap published-vector synthetic RF for phone correctness checks, test-only."""
from pathlib import Path
import argparse,struct,zipfile,hashlib,json
r=Path(__file__).resolve().parents[2]
p=argparse.ArgumentParser();p.add_argument('output',type=Path);args=p.parse_args()
root=r/'core/src/test/resources/decoders/adsb'
data=(root/'impaired-2048000.cu8').read_bytes()
meta=json.loads((root/'PROVENANCE.json').read_text())
record=next(x for x in meta['fixtures'] if x['file']=='impaired-2048000.cu8')
assert hashlib.sha256(data).hexdigest()==record['sha256']
# Quiet padding is explicit synthetic reference data, not fabricated EOF samples.
quiet=bytes([128,128])*2048000
payload=quiet+data+quiet
header=struct.pack('>8siqiqq?iiii?i?i',b'ASDRIQ02',2048000,1090000000,-1,0,len(payload)//2,True,1,12500,10000,2800,False,-50,True,0)
assert len(header)==67 and len(payload)//2<5*2048000
with zipfile.ZipFile(args.output,'w',zipfile.ZIP_DEFLATED) as z:
 z.writestr('ADS-B-synthetic-1090MHz.iq',header+payload)
 z.writestr('README.txt','''Synthetic ADS-B correctness clip, published reference vectors, not live planes.
Unzip, Library > menu > Import IQ, select ADS-B-synthetic-1090MHz.iq.
Clear ADS-B history, then choose Decode ADS-B (IQ) from the item menu once.
Expect five validated frames, four ICAOs, callsign KLM1023, and a position
for 40621D near the Netherlands at 38000 ft. These are published example data,
not current aircraft positions. Other fields are in the five reference frames.
Check the pooled route and replay completion. The synthetic clip uses UTC=0.
This approximately 2-second clip is a correctness check, not a phone CPU benchmark.
The source package includes tools/adsb/make_fixtures.py and make_phone_clip.py.
Published-vector provenance is included here. Never package this clip in APK assets.
''')
 z.write(root/'published.hex','expected-frames.hex');z.write(root/'PROVENANCE.json','PROVENANCE.json')
 z.write(r/'tools/adsb/NOTICE.md','NOTICE.md');z.write(r/'LICENSE','GPL-3.0.txt')
print(args.output)
