#!/usr/bin/env python3
"""Owned, generated CU8 display reference. No recorded RF or decoder frames."""
from pathlib import Path
import argparse, hashlib, json, struct, zipfile
import numpy as np
p=argparse.ArgumentParser();p.add_argument('output',type=Path);a=p.parse_args()
rate=1024000;seconds=5;count=rate*seconds
random=np.random.default_rng(20261104)
header=struct.pack('>8siqiqq?iiii?i?i',b'ASDRIQ02',rate,100000000,-1,0,count,True,1,12500,10000,2800,False,-50,True,0)
assert len(header)==67
payload=bytearray(header)
# Absolute sample phases keep the tones continuous across all 16384-sample blocks.
for first in range(0,count,16384):
 n=np.arange(first,min(first+16384,count),dtype=np.float64)
 tone=12*np.exp(2j*np.pi*128000*n/rate)+0.35*np.exp(-2j*np.pi*64000*n/rate)
 iq=np.empty((len(n),2),dtype=np.uint8)
 iq[:,0]=np.clip(np.rint(127.5+tone.real+random.normal(0,6,len(n))),0,255).astype(np.uint8)
 iq[:,1]=np.clip(np.rint(127.5+tone.imag+random.normal(0,6,len(n))),0,255).astype(np.uint8)
 payload.extend(iq.tobytes())
name='zare-spectrum-tones-noise.asdriq'
notes='''Zare 0.37 generated spectrum reference (GPL-3.0-or-later).
Import the .asdriq file through Library, then Replay IQ. Mute playback if desired.
Five seconds, 1.024 MS/s, hardware center 100 MHz; exact 67-byte ASDRIQ02 header.
Strong tone: 100.128 MHz, amplitude 12/127.5 (about -20.53 dBFS).
Weak tone: 99.936 MHz, amplitude 0.35/127.5 (about -51.23 dBFS before noise).
Complex white noise: standard deviation 6 counts per component; fixed seed.
The weak peak includes noise, so its displayed level will exceed tone-only power.
Use full span, automatic levels. Both peaks should stay in place; no broadening
from frequency averaging. With temporal smoothing OFF, Welch averaging should
still reduce the noise grass. Replay again to compare. There are no decoded
packets in this display-only fixture. This is not a phone CPU benchmark or RF
sensitivity test. SHA256 and generation settings are in manifest.json.
'''
manifest={'clip':name,'sha256':hashlib.sha256(payload).hexdigest(),'samples':count,'rate':rate,'centerHz':100000000,'seed':20261104,'source':'generated; not received RF','license':'GPL-3.0-or-later'}
a.output.parent.mkdir(parents=True,exist_ok=True)
with zipfile.ZipFile(a.output,'w',zipfile.ZIP_DEFLATED) as z:
 z.writestr(name,payload);z.writestr('README.txt',notes);z.writestr('manifest.json',json.dumps(manifest,indent=2)+'\n');z.write(Path(__file__).resolve().parents[2]/'LICENSE','GPL-3.0.txt');z.write(__file__,'make_phone_clip.py')
print(json.dumps(manifest));print(a.output)
