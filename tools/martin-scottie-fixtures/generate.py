#!/usr/bin/env python3
"""Independent encoder port from SSTVEncoder2, Olga Miller, Apache-2.0.
Pinned upstream: 8576681b647fd7e56fad33da936b3a0b0edcbc81. Original sources/license
are beside this script. Changes: NumPy/Pillow desktop backend, synthetic testcard.
No production decoder imports. Generated image/audio are CC0; the encoder port
remains Apache-2.0.
"""
from pathlib import Path
import numpy as np
from PIL import Image
import wave,hashlib
root=Path(__file__).resolve().parents[2]/'core/src/test/resources/decoders'
rate=16000
palette=np.array([[200,40,40],[40,190,40],[40,40,200],[180,180,40],[40,180,180],[180,40,180],[180,180,180],[40,40,40]],dtype=np.uint8)
y,x=np.indices((256,320));rgb=palette[(x//40+y//32)%8]
Image.fromarray(rgb).save(root/'martin-scottie-expected.png')
for name,code,scan in [('martin-m1',44,146.432),('martin-m2',40,73.216),('scottie-s1',60,138.24),('scottie-s2',56,88.064)]:
 segments=[]
 def tone(ms,f):segments.append(np.full(round(ms*rate/1000),f,dtype=float))
 def channel(row,c):
  n=round(scan*rate/1000);segments.append(1500+800*rgb[row,np.arange(n)*320//n,c].astype(float)/255)
 tone(300,1900);tone(10,1200);tone(300,1900);tone(30,1200)
 bits=[code>>i&1 for i in range(7)]
 for b in bits+[sum(bits)%2]:tone(30,1100 if b else 1300)
 tone(30,1200)
 for row in range(256):
  if name.startswith('martin'):
   tone(4.862,1200);tone(.572,1500);channel(row,1);tone(.572,1500);channel(row,2);tone(.572,1500);channel(row,0);tone(.572,1500)
  else:
   if row==0:tone(9,1200)
   tone(1.5,1500);channel(row,1);tone(1.5,1500);channel(row,2);tone(9,1200);tone(1.5,1500);channel(row,0)
 freq=np.concatenate(segments);pcm=(np.sin(np.cumsum(freq)*2*np.pi/rate)*24000).astype('<i2')
 path=root/(name+'-16000.wav')
 with wave.open(str(path),'wb') as w:w.setnchannels(1);w.setsampwidth(2);w.setframerate(rate);w.writeframes(pcm.tobytes())
 print(path.name,len(pcm),hashlib.sha256(path.read_bytes()).hexdigest())
