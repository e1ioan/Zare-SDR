#!/usr/bin/env python3
"""TEST ONLY: pinned discriminator -> synthetic CU8 IQ, outside published source.
This derived recording inherits the source recording's redistribution restriction.
Not an independently captured RF fixture. NumPy is required, memory is bounded.
"""
from pathlib import Path
import argparse, hashlib, json
import numpy as np
ROOT=Path(__file__).resolve().parents[2]
pin=json.loads(Path(__file__).with_name('PINNED.json').read_text())
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('input',type=Path);p.add_argument('output',type=Path)
p.add_argument('--rate',type=int,choices=[1024000,2048000],default=1024000)
p.add_argument('--offset',type=int,default=100000)
a=p.parse_args()
if a.output.resolve().is_relative_to(ROOT):raise SystemExit('Derived IQ must stay outside the source tree')
if abs(a.offset)>a.rate//2-8000:raise SystemExit('Invalid channel offset')
raw=a.input.read_bytes()
if hashlib.sha256(raw).hexdigest()!=pin['fixture']['sha256']:raise SystemExit('Use the checksum-pinned discriminator fixture')
dis=np.frombuffer(raw,dtype='<i2').astype(np.float64)
phase=np.concatenate(([0.0],np.cumsum(dis*(2*np.pi*4000/(32768*48000)))))
count=len(dis)*a.rate//48000
# Piecewise-linear integrated phase means piecewise-constant discriminator;
# production frontend uses independent FIR/NCO/rational demodulation.
digest=hashlib.sha256()
with a.output.open('wb') as out:
 for start in range(0,count,65536):
  index=np.arange(start,min(count,start+65536),dtype=np.float64)
  t=index*48000/a.rate;left=t.astype(np.int64);fraction=t-left
  angle=phase[left]+(phase[left+1]-phase[left])*fraction+2*np.pi*a.offset*index/a.rate
  iq=np.empty((len(index),2),dtype=np.uint8)
  iq[:,0]=np.rint(127.5+100*np.cos(angle)).astype(np.uint8)
  iq[:,1]=np.rint(127.5+100*np.sin(angle)).astype(np.uint8)
  block=iq.tobytes();out.write(block);digest.update(block)
print(json.dumps({'kind':'synthetic remodulation, NOT captured RF','rate':a.rate,'offset':a.offset,
                  'complexSamples':count,'sourceSha256':pin['fixture']['sha256'],
                  'sha256':digest.hexdigest()}))
