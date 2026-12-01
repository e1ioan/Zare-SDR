"""CC0-1.0 harness/derived WAV. Independent encoder is bundled unmodified MIT
pySSTV c264d6a3c198af852d87df8af737ffb1443f610e. No Zare constants imported.
Use the baseline CC0 pd120-expected.png test card; only modulation mode differs.
Run with CPython/Pillow; NumPy/SciPy reproduce the adverse short fixture.
"""
import random, wave, hashlib
from pathlib import Path
from PIL import Image
from pysstv.color import PD180
root=Path(__file__).resolve().parent
random.seed(18044100)
image=Image.open(root/'pd120-expected.png').convert('RGB')
encoder=PD180(image,44100,16)
output=root/'pd180-44100.wav'
encoder.write_wav(str(output))
with wave.open(str(output),'rb') as w:
    params=w.getparams();raw=w.readframes(w.getnframes())
with wave.open(str(output),'wb') as w:
    w.setparams(params);w.writeframes(raw+bytes(44100//5*2))
import numpy as np
from scipy.signal import hilbert
audio=np.frombuffer(raw,dtype='<i2').astype(float)[:44100*4]/32768
t=np.arange(len(audio))/44100
shifted=np.real(hilbert(audio)*np.exp(2j*np.pi*40*t))
rng=np.random.default_rng(18054321)
noisy=np.concatenate([rng.normal(0,.01,11025),.7*shifted+rng.normal(0,.01,len(audio)),np.zeros(4410)])
with wave.open(str(root/'pd180-noisy-offset40.wav'),'wb') as w:
    w.setparams(params);w.writeframes((np.clip(noisy,-1,1)*32767).astype('<i2').tobytes())
for name in ['pd180-44100.wav','pd180-noisy-offset40.wav']:
    path=root/name;print(name,path.stat().st_size,hashlib.sha256(path.read_bytes()).hexdigest())
