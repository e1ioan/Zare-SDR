#!/usr/bin/env python3
"""Owned synthetic IQ, not extracted RF. Requires existing NumPy/SciPy test deps.
Published CRC-valid ADS-B payloads, band-limited complex carrier, seeded noise.
"""
from pathlib import Path
import hashlib,json
import numpy as np
import scipy
from scipy.signal import firwin,lfilter
ROOT=Path(__file__).resolve().parents[2]
out=ROOT/'core/src/test/resources/decoders/adsb/interpolation'
out.mkdir(parents=True,exist_ok=True)
frames=['8D4840D6202CC371C32CE0576098','8D40621D58C382D690C8AC2863A7','8D40621D58C386435CC412692AD6','8D485020994409940838175B284F']
results=[]
for rate in [2000000,2048000]:
 for corrupt in [False,True]:
  rng=np.random.default_rng(109013);parts=[]
  for scene in range(16):
   n=1024;over=8;high=rate*over;times=np.arange(n*over)/high*1e6;start=50+(scene%8)*.061
   raw=bytearray.fromhex(frames[scene%len(frames)])
   if corrupt:raw[6]^=1 # Change transmitted payload, keep its original CRC.
   bits=np.unpackbits(np.frombuffer(raw,dtype=np.uint8));env=np.zeros(n*over)
   for t in [0,1,3.5,4.5]+[8+i+(.0 if b else .5)for i,b in enumerate(bits)]:
    env[(times>=start+t)&(times<start+t+.5)]=1
   envelope=lfilter(firwin(65,[550000,650000][scene//8],fs=high),[1],env)
   carrier=np.exp(2j*np.pi*(110000+scene%4*70000)*np.arange(n*over)/high+1j*.3*scene)
   sig=(envelope*carrier)[::over]*.3+(rng.normal(size=n)+1j*rng.normal(size=n))*.003
   iq=np.stack([sig.real,sig.imag],1)
   parts.append(np.clip(np.rint(iq*127.5+127.5),0,255).astype(np.uint8))
  file=out/f'{"bad-crc" if corrupt else "smeared"}-{rate}.cu8';file.write_bytes(np.concatenate(parts).tobytes())
  results.append(dict(file=file.name,sha256=hashlib.sha256(file.read_bytes()).hexdigest(),expectedFrames=0 if corrupt else 16))
(out/'PROVENANCE.json').write_text(json.dumps(dict(generator='tools/adsb/make_interpolation_fixtures.py',synthetic=True,license='GPL-3.0-or-later',numpy=np.__version__,scipy=scipy.__version__,frames=frames,seed=109013,results=results),indent=2)+'\n')
