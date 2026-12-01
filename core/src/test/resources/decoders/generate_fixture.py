"""Reproducible external encoder fixture. Run from this directory with Pillow.
Bundled pySSTV is unmodified MIT upstream at c264d6a3c198af852d87df8af737ffb1443f610e.
Our image/audio are CC0. No Zare constants or algorithms imported here.
"""
import random, wave, array, hashlib
from pathlib import Path
from PIL import Image
from pysstv.color import PD120
random.seed(12345)
root = Path(__file__).resolve().parent
palette = [(24,24,24),(224,224,224),(220,32,32),(32,220,32),
           (32,32,220),(220,220,32),(32,220,220),(220,32,220)]
image=Image.new('RGB',(640,496))
for y in range(496):
    for x in range(640):
        image.putpixel((x,y),palette[(x//80+y//62)%8])
image.save(root/'pd120-expected.png')
encoder=PD120(image,44100,16)
encoder.write_wav(str(root/'pd120-44100.wav'))
# Add silence for FIR lookahead at end; byte content remains deterministic.
with wave.open(str(root/'pd120-44100.wav'),'rb') as w:
    params=w.getparams(); raw=w.readframes(w.getnframes())
with wave.open(str(root/'pd120-44100.wav'),'wb') as w:
    w.setparams(params);w.writeframes(raw+bytes(44100//5*2))
for f in ['pd120-expected.png','pd120-44100.wav']:
    p=root/f; print(f,p.stat().st_size,hashlib.sha256(p.read_bytes()).hexdigest())

# Adverse short fixture: independent Hilbert frequency shift, noise and uncertain start.
import numpy as np
from scipy.signal import hilbert
audio=np.frombuffer(raw,dtype='<i2').astype(float)/32768
audio=audio[:44100*3]
t=np.arange(len(audio))/44100
shifted=np.real(hilbert(audio)*np.exp(2j*np.pi*40*t))
rng=np.random.default_rng(54321)
noisy=np.concatenate([rng.normal(0,.01,11025),.7*shifted+rng.normal(0,.01,len(audio)),np.zeros(4410)])
with wave.open(str(root/'pd120-noisy-offset40.wav'),'wb') as w:
    w.setparams(params);w.writeframes((np.clip(noisy,-1,1)*32767).astype('<i2').tobytes())
