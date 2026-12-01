#!/usr/bin/env python3
"""Ordered parameter agreement with DSD-FME -Z log; not a ground-truth BER test."""
import argparse,csv,difflib,json,re
from pathlib import Path
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('fme_log',type=Path);p.add_argument('ambe_csv',type=Path,nargs='+');a=p.parse_args()
fields=[[0,1,2,3,37,38,39],[4,5,6,7,35],[8,9,10,11,36],[12,13,14,15,16,17,18,19,43],[20,21,22,23,40,41,42],[24,25,26,27,44],[28,29,30,45],[31,32,33,46],[34,47,48]]
reference=[]
for h in re.findall(r'AMBE ([0-9A-F]{14}) err =',a.fme_log.read_text()):
    bits=f'{int(h,16):056b}'[:49]
    reference.append(tuple(int(''.join(bits[j] for j in f),2) for f in fields))
if not reference:raise SystemExit('No AMBE frames in -Z log')
rows=[]
for file in a.ambe_csv:
    data=list(csv.reader(file.open()));params=[tuple(map(int,r[1:10])) for r in data]
    matches=sum(n for i,j,n in difflib.SequenceMatcher(None,params,reference,autojunk=False).get_matching_blocks())
    rows.append(dict(file=file.name,frames=len(data),orderedExactParameterMatches=matches,reportedCorrectedBits=sum(int(r[10]) for r in data)))
print(json.dumps(dict(referenceFrames=len(reference),comparisons=rows,limits='Separate demodulation/protocol decisions with shared filter ancestry and mbelib; ordered equality does not prove ground truth, intelligibility or gap-free playback.'),indent=2))
