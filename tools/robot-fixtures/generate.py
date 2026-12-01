#!/usr/bin/env python3
"""Independent fixture encoder ported from Olga Miller SSTVEncoder2, Apache-2.0.
Copyright 2017 Olga Miller <olga.rgb@gmail.com>
Changes: desktop NumPy tone synthesis, generated testcard, no Android dependency.
See upstream/*.java (commit 8576681b647fd7e56fad33da936b3a0b0edcbc81).
No dependency on the production decoder or its timing constants.
"""
from pathlib import Path
import numpy as np
from PIL import Image
import wave, json, hashlib
out=Path(__file__).resolve().parents[2]/'core/src/test/resources/decoders'
rate=16000
# Color patches with row bands make channel, parity, line order and geometry observable.
colors=np.array([[200,40,40],[40,190,40],[40,40,200],[180,180,40],[40,180,180],[180,40,180],[180,180,180],[40,40,40]])
rgb=np.empty((240,320,3),dtype=np.uint8)
for y in range(240):
 for x in range(320): rgb[y,x]=colors[(x//40+y//30)%8]
Image.fromarray(rgb).save(out/'robot-expected.png')
r,g,b=rgb.astype(float).transpose(2,0,1)
y=np.clip(np.round(16+.257*r+.504*g+.098*b),0,255)
u=np.clip(np.round(128-.148*r-.291*g+.439*b),0,255)
v=np.clip(np.round(128+.439*r-.368*g-.071*b),0,255)
for mode,code in [(36,8),(72,12)]:
 segments=[]
 def tone(ms,f): segments.append(np.full(round(ms*rate/1000),f,dtype=float))
 def scan(ms,channel,row):
  n=round(ms*rate/1000);segments.append(1500+800*channel[row,(np.arange(n)*320)//n]/255)
 tone(300,1900);tone(10,1200);tone(300,1900);tone(30,1200)
 bits=[(code>>i)&1 for i in range(7)]
 for bit in bits+[sum(bits)%2]: tone(30,1100 if bit else 1300)
 tone(30,1200)
 for row in range(240):
  tone(9,1200);tone(3,1500)
  if mode==36:
   scan(88,y,row);tone(4.5,1500 if row%2==0 else 2300);tone(1.5,1900);scan(44,v if row%2==0 else u,row)
  else:
   scan(138,y,row);tone(4.5,1500);tone(1.5,1900);scan(69,v,row);tone(4.5,2300);tone(1.5,1900);scan(69,u,row)
 frequency=np.concatenate(segments)
 pcm=(np.sin(np.cumsum(frequency)*2*np.pi/rate)*24000).astype('<i2')
 path=out/f'robot{mode}-16000.wav'
 with wave.open(str(path),'wb') as w: w.setnchannels(1);w.setsampwidth(2);w.setframerate(rate);w.writeframes(pcm.tobytes())
 print(path.name,len(pcm),hashlib.sha256(path.read_bytes()).hexdigest())
