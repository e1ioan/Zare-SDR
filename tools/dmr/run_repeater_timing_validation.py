#!/usr/bin/env python3
"""Clock/phase stress of independently encoded repeater fixtures, host only.
Run run_iq_validation.py first in the same external --work directory.
"""
import argparse,json,subprocess
from pathlib import Path
import numpy as np
ROOT=Path(__file__).resolve().parents[2]
def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--work',required=True,type=Path)
    a=p.parse_args();w=a.work.resolve()
    if w.is_relative_to(ROOT):raise SystemExit('Work must be outside source')
    cases=[]
    for mode in ['dual','protected','pi-only','so-only','unknown','corrupt']:
        raw=np.fromfile(w/(mode+'.dis'),dtype='<i2')
        for ppm in [-100,0,100]:
            for phase in ([0,3,6,9] if mode=='dual' else [0,5]):
                # Whole-input resampling deliberately changes symbol clock and
                # entry phase; output still has its own honest 48k sample grid.
                t=phase+np.arange(int((len(raw)-phase)/(1+ppm*1e-6)))*(1+ppm*1e-6)
                samples=np.rint(np.interp(t,np.arange(len(raw)),raw)).astype('<i2')
                file=w/f'timing-{mode}-{ppm}-{phase}.dis';samples.tofile(file)
                r=subprocess.run([str(w/'build/dmr_protocol_test'),str(file),mode],capture_output=True,text=True,check=True)
                cases.append(dict(mode=mode,clockPpm=ppm,entryPhaseSamples=phase,result=r.stdout.strip()))
    result=dict(scope='Host synthetic protocol with resampled symbol clocks; not RF/phone acceptance.',cases=cases)
    (w/'TIMING_RESULT.json').write_text(json.dumps(result,indent=2)+'\n')
    print('Repeater timing:',len(cases),'clock/entry/privacy/identity cases passed')
if __name__=='__main__':main()
