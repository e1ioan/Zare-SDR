"""Exercise the real OpenDMR fixed-point encoder and firmware TX functions on synthetic PCM."""
import argparse
from pathlib import Path
import subprocess
import numpy as np
p=argparse.ArgumentParser()
for name in ('repo','vectors','codec2_bin','out'): p.add_argument(name,type=Path)
args=p.parse_args()
root=args.repo.resolve()
assert subprocess.check_output(['git','-C',root,'rev-parse','HEAD'],text=True).strip()=='9346b7b807b2c3f8dd7a29ff4cbc2017dd6a7823'
out=args.out.resolve()
out.mkdir(exist_ok=True,parents=True)
def run(*cmd): subprocess.run(list(map(str,cmd)),check=True)
def build(tool,*sources):
    run('gcc','-O2','-I'+str(root/'src/services'),root/'m17/c'/f'{tool}.c',
        *[root/'src/services'/f'{s}.c' for s in sources],'-lm','-o',out/tool)
build('c2enc_run','c2enc','c2dec')
build('m17_tx_test','m17_core')
vec=args.vectors
run(out/'c2enc_run',vec/'source.raw',vec/'opendmr.bits')
run(out/'m17_tx_test',vec/'opendmr.bits',out/'opendmr-frames.txt','VA3BPF')
run(args.codec2_bin/'c2dec','3200',vec/'opendmr.bits',vec/'opendmr.pcm')
levels=np.array([1,3,-1,-3],np.int8)
symbols=[bytes([3,253])*96]
for line in (out/'opendmr-frames.txt').read_text().splitlines():
    kind,size,hexdata=line.split()
    data=bytes.fromhex(hexdata)
    assert len(data)==int(size)==48
    symbols.append(bytes(levels[[(b>>shift)&3 for b in data for shift in (6,4,2,0)]]))
(vec/'opendmr.sym').write_bytes(b''.join(symbols))

import hashlib, json
(vec/'opendmr-hashes.json').write_text(json.dumps({
    f.name: hashlib.sha256(f.read_bytes()).hexdigest()
    for f in sorted(vec.glob('opendmr.*'))
}, indent=2)+'\n')
