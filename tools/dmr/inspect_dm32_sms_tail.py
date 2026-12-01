#!/usr/bin/env python3
"""Optional private diagnostic for the observed DM-32UV M-SMS late RF windows.
Run analyze_data_capture.py first; --analysis may repeat. Never accepts payloads.
Requires NumPy/SciPy; all output stays outside source. Window offsets describe
these captures, not a protocol rule or a production reassembly exception.
"""
import argparse,json
from pathlib import Path
import numpy as np
from scipy.signal import resample_poly

p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--analysis',type=Path,action='append',required=True)
p.add_argument('--output',type=Path,required=True)
a=p.parse_args();root=Path(__file__).resolve().parents[2]
assert not a.output.resolve().is_relative_to(root)
out=[]
for directory in a.analysis:
    report=json.loads((directory/'CAPTURE_RESULT.json').read_text());rate=report['rate']
    iq=np.memmap(directory/'private-input.cu8',np.uint8).reshape(-1,2)
    assert rate%64000==0
    for header in report['headers']:
        start=header['observedComplexSample'];blocks=header['declaredBlocks']
        measurements={}
        for label,begin,end in [('header',-.026,-.003),('laterRF',blocks*.06+.22,blocks*.06+.32)]:
            first=max(0,int(start+rate*begin));last=min(len(iq),int(start+rate*end))
            raw=iq[first:last].astype(np.float32)-127.5
            z=resample_poly(raw[:,0]+1j*raw[:,1],1,rate//64000)
            fm=np.angle(z[1:]*z[:-1].conj())*64000/(2*np.pi)
            measurements[label]={'firstSample':first,'lastSample':last,
                'rmsAdcCounts':float(np.sqrt((raw*raw).mean())),
                'fmMeanHz':float(np.mean(fm)),'fmStdHz':float(np.std(fm))}
        out.append({'recordingSha256':report['recordingSha256'],'headerSample':start,'measurements':measurements})
result={'scope':'Private RF diagnostic measurements only; not accepted packet decoding.',
    'method':'CU8 minus 127.5; resample_poly IQ to 64kHz; phase difference FM. Fixed windows after observed header, no payload guesses.',
    'interpretation':'Later RF has much smaller FM spread than decoded headers. It has not supplied a recovered final data block. Cause remains unassigned.',
    'numpyVersion':np.__version__,'measurements':out}
a.output.write_text(json.dumps(result,indent=2)+'\n');print('Wrote metadata-only tail measurements')
