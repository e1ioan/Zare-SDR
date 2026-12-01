#!/usr/bin/env python3
"""Independent fixtures: MIT pySSTV and Apache-2.0 SSTVEncoder2, not Zare DSP.
PD90/Wraase use unmodified bundled pySSTV c264d6a3c198af852d87df8af737ffb1443f610e.
PD50 only supplies its standard VIS/scan to that external encoder. Scottie DX is a
NumPy desktop port of SSTVEncoder2 8576681b647fd7e56fad33da936b3a0b0edcbc81.
The generator remains Apache-2.0; generated image/audio are CC0. pySSTV remains MIT.
"""
from pathlib import Path
import sys,random,wave,hashlib
sys.dont_write_bytecode=True
import numpy as np
from PIL import Image
root=Path(__file__).resolve().parents[2]/'core/src/test/resources/decoders'
sys.path.insert(0,str(root))
from pysstv.color import PD90, WraaseSC2180
class PD50(PD90):
 VIS_CODE=93
 PIXEL=.286
palette=np.array([[200,40,40],[40,190,40],[40,40,200],[180,180,40],[40,180,180],[180,40,180],[180,180,180],[40,40,40]],dtype=np.uint8)
y,x=np.indices((256,320));rgb=palette[(x//40+y//32)%8];image=Image.fromarray(rgb)
image.save(root/'extra-sstv-expected.png')
for name,encoder in [('pd50',PD50),('pd90',PD90),('wraase-sc2-180',WraaseSC2180)]:
 random.seed(721)
 encoder(image,16000,16).write_wav(str(root/(name+'-16000.wav')))
# Independent Scottie encoder's initial sync + G/B/pre-red sync/R structure.
segments=[];rate=16000
round_samples=lambda ms:int(np.floor(ms*rate/1000+.5)) # Java Math.round
scan=round_samples(345.6)
def tone(ms,f):segments.append(np.full(round_samples(ms),f,dtype=float))
def channel(row,c):segments.append(1500+800*rgb[row,np.arange(scan)*320//scan,c].astype(float)/255)
code=76
tone(300,1900);tone(10,1200);tone(300,1900);tone(30,1200)
bits=[code>>i&1 for i in range(7)]
for b in bits+[sum(bits)%2]:tone(30,1100 if b else 1300)
tone(30,1200)
for row in range(256):
 if row==0:tone(9,1200)
 tone(1.5,1500);channel(row,1);tone(1.5,1500);channel(row,2);tone(9,1200);tone(1.5,1500);channel(row,0)
freq=np.concatenate(segments);pcm=(np.sin(np.cumsum(freq)*2*np.pi/rate)*24000).astype('<i2')
with wave.open(str(root/'scottie-dx-16000.wav'),'wb') as w:w.setnchannels(1);w.setsampwidth(2);w.setframerate(rate);w.writeframes(pcm.tobytes())
for name in ['pd50','pd90','scottie-dx','wraase-sc2-180']:
 p=root/(name+'-16000.wav')
 with wave.open(str(p)) as w:print(p.name,w.getnframes(),hashlib.sha256(p.read_bytes()).hexdigest())
