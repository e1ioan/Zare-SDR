#!/usr/bin/env python3
"""Export the final v2/2 MS/s image fixture from run_wenet_tests as importable SigMF.
Generated fixture only; 434 MHz is a metadata example, not a suggested flight frequency.
"""
import argparse,io,json,tarfile
from pathlib import Path
import numpy as np
p=argparse.ArgumentParser();p.add_argument('--work',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args()
assert (a.work/'results.json').is_file(), 'Finish run_wenet_tests.py first'
iq=np.fromfile(a.work/'image-iq.cf32',dtype='<f4')
assert len(iq)>0 and len(iq)%2==0 and np.isfinite(iq).all()
x=np.clip(iq*.2,-.99,.99)*32768
# Match C++ lround, including negative halfway values.
data=np.where(x>=0,np.floor(x+.5),np.ceil(x-.5)).astype('<i2').tobytes()
meta={'global':{'core:datatype':'ci16_le','core:sample_rate':2000000,'core:version':'1.0.0',
 'core:description':'Synthetic Wenet v2: ZARE IDs 7,8,9; 52 packets; ID7 partial, IDs8/9 complete. Select Wenet v2 before replay.',
 'core:recorder':'Zare pinned upstream Wenet test'},'captures':[{'core:sample_start':0,'core:frequency':434000000}],'annotations':[]}
a.output.parent.mkdir(parents=True,exist_ok=True)
assert a.output.suffix == '.sigmf', 'Use .sigmf: Zare imports uncompressed USTAR, not ZIP'
with tarfile.open(a.output,'w',format=tarfile.USTAR_FORMAT) as archive:
 for name,contents in [('wenet-v2.sigmf-meta',json.dumps(meta,indent=2).encode()),('wenet-v2.sigmf-data',data)]:
  member=tarfile.TarInfo(name);member.size=len(contents);member.mtime=0
  archive.addfile(member,io.BytesIO(contents))
print(a.output.resolve(), len(data)//4,'complex samples; CS16, 2 MS/s; synthetic')
