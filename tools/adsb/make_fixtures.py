#!/usr/bin/env python3
"""Supplemental RF synthesis of published external Mode-S frames.
The independent dump1090 oracle must decode these; this is not an encoder
conformance oracle. Only Python standard library. Deterministic CU8 RF.
"""
import math, random, json, hashlib
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]
DEST=ROOT/'core/src/test/resources/decoders/adsb'
VECTORS=[
 '8D4840D6202CC371C32CE0576098', # KLM1023 identity, mode-s.org
 '8D40621D58C382D690C8AC2863A7', # even airborne, 38000 ft
 '8D40621D58C386435CC412692AD6', # odd airborne
 '8D485020994409940838175B284F', # ground velocity
 '8DA05F219B06B6AF189400CBC33F', # air velocity
]
def synth(rate,impaired=False,stress=False):
 rng=random.Random(1090);pulses=[];bits=[]
 for k,h in enumerate(VECTORS):
  start=1000+k*500
  for a in (0,1,3.5,4.5): pulses.append((start+a,start+a+.5))
  for i in range(112):
   one=(int(h[i//4],16)>>(3-i%4))&1
   a=start+8+i+(0 if one else .5);pulses.append((a,a+.5))
 n=round((start+500)*rate/1e6);out=bytearray();p=0
 # Samples are average over their aperture. Exact durations are not relabelled.
 drift=1.000025 if impaired else 1
 phase=(.19 if stress else .05) if impaired else 0
 for i in range(n):
  lo=(i+phase)/rate*1e6*drift;hi=(i+1+phase)/rate*1e6*drift
  while p<len(pulses) and pulses[p][1]<=lo:p+=1
  energy=0;q=p
  while q<len(pulses) and pulses[q][0]<hi:
   energy+=max(0,min(hi,pulses[q][1])-max(lo,pulses[q][0]));q+=1
  amp=75*energy/(hi-lo);angle=2*math.pi*(35000 if impaired else 0)*i/rate
  sigma=2 if impaired else 0
  for v in (amp*math.cos(angle),amp*math.sin(angle)):
   out.append(max(0,min(255,round(127.5+v+rng.gauss(0,sigma)))))
 return bytes(out)
def main():
 DEST.mkdir(parents=True,exist_ok=True)
 (DEST/'published.hex').write_text('\n'.join(VECTORS)+'\n')
 records=[]
 for rate,imp,stress in [(2000000,False,False),(2048000,False,False),(2048000,True,False),(2048000,True,True)]:
  name=f'{"stress" if stress else "impaired" if imp else "clean"}-{rate}.cu8';b=synth(rate,imp,stress);(DEST/name).write_bytes(b)
  records.append(dict(file=name,sha256=hashlib.sha256(b).hexdigest(),rate=rate,center=1090000000,format='CU8',synthetic=True,clockDriftPpm=25 if imp else 0,carrierOffsetHz=35000 if imp else 0,noiseSigma=2 if imp else 0,samplePhase=.19 if stress else .05 if imp else 0,frames=VECTORS))
 (DEST/'PROVENANCE.json').write_text(json.dumps(dict(description='Supplemental synthesis; dump1090 independent oracle required',references=['https://mode-s.org/1090mhz/content/ads-b/2-identification.html','https://mode-s.org/1090mhz/content/ads-b/3-airborne-position.html','https://mode-s.org/1090mhz/content/ads-b/5-airborne-velocity.html'],fixtures=records),indent=2)+'\n')
if __name__=='__main__':main()
