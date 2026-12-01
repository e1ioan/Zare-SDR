#!/usr/bin/env python3
"""Two synthetic five-second captures with an independently encoded M17 stream alongside the selected frequency."""
import sys,json,hashlib,importlib.util
from pathlib import Path
import numpy as np
root=Path(__file__).resolve().parents[2];out=Path(sys.argv[1]).resolve();out.mkdir(parents=True,exist_ok=True)
sym=Path(sys.argv[2])/'3200.sym';assert hashlib.sha256(sym.read_bytes()).hexdigest()==json.loads((root/'tools/m17/golden-sha256.json').read_text())[sym.name]
spec=importlib.util.spec_from_file_location('m17rf',root/'tools/m17/rf.py');m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)
rows=[]
for rate,width in ((1024000,2),(8192000,4)):
    z=m.iq(np.fromfile(sym,'i1'),rate,offset=0);path=out/('peer-'+str(rate)+'.iq')
    n=rate*5
    with path.open('wb') as dest:
        for first in range(0,n,rate//8):
            idx=np.arange(first,min(first+rate//8,n));t=idx/rate
            peer=z[idx%len(z)]*np.exp(2j*np.pi*40000*t)
            carrier=.16*np.exp(-2j*np.pi*75000*t)*(t%.096<.040)
            dest.write(m.wire(peer+carrier,'cu8' if width==2 else 'cs16'))
    rows.append(dict(name='peer-'+str(rate),file=str(path),dataOffset=0,width=width,rate=rate,center=433400000,target=433325000,
        bandwidth=rate,start=0,samples=n,peerOffset=40000))
(out/'perf.json').write_text(json.dumps(rows))
