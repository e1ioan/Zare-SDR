"""CC0 deterministic channel simulation from bundled independent pySSTV fixtures.
Not an off-air recording. Requires NumPy/SciPy. No production decoder import.
Masks every third sync, jitters each pair's duration, filters/offsets/clips/fades,
then removes the header and begins mid-pair. No five intact syncs can occur in a row.
"""
from pathlib import Path
import wave, hashlib
import numpy as np
from scipy.signal import resample, resample_poly, butter, sosfilt, hilbert
root=Path(__file__).resolve().parent
for mode,pixel in [(120,.000190),(180,.000286)]:
 rng=np.random.default_rng(381+mode)
 with wave.open(str(root/f'pd{mode}-44100.wav'),'rb') as w:
  rate=w.getframerate();raw=np.frombuffer(w.readframes(rate*24),'<i2').astype(float)/32768
 # Independent encoder's documented PD timings. Header is 910 ms.
 header=round(.910*rate);period=.020+.002080+4*640*pixel
 chunks=[raw[:header]];i=0
 while header+round((i+1)*period*rate)<=len(raw):
  line=raw[header+round(i*period*rate):header+round((i+1)*period*rate)].copy()
  if i%3==2: line[:round(.020*rate)]=0
  jitter=rng.uniform(-.0025,.0025)
  chunks.append(resample(line,len(line)+round(jitter*rate)));i+=1
 audio=np.concatenate(chunks)
 t=np.arange(len(audio))/rate
 audio=np.real(hilbert(audio)*np.exp(2j*np.pi*25*t))
 audio=sosfilt(butter(4,[950,2600],btype='bandpass',fs=rate,output='sos'),audio)
 gain=.55+.16*np.sin(2*np.pi*t/.93)
 gain[((t>7)&(t<7.6))|((t>15)&(t<15.5))]=0
 audio=np.tanh(1.4*(audio*gain+rng.normal(0,.035,len(audio))))
 audio=audio[round(3.137*rate):round(21.137*rate)]
 audio=resample_poly(audio,160,441)
 path=root/f'pd{mode}-radio-sim-16000.wav'
 with wave.open(str(path),'wb') as w:
  w.setnchannels(1);w.setsampwidth(2);w.setframerate(16000);w.writeframes((np.clip(audio,-1,1)*32767).astype('<i2').tobytes())
 print(path.name,len(audio),hashlib.sha256(path.read_bytes()).hexdigest())
