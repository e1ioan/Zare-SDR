#!/usr/bin/env python3
"""Independent wide search for an on-burst clock and timing on the private 434.475 MHz IQ recording."""
import json,sys,tarfile
from pathlib import Path
import numpy as np
from scipy.signal import firwin,resample_poly,butter,sosfiltfilt,find_peaks
from scipy.ndimage import uniform_filter1d,binary_closing
src=Path(sys.argv[1])
with tarfile.open(src,'r:') as a:
    meta=json.load(a.extractfile(next(e for e in a if e.name.endswith('.sigmf-meta'))))
    data=next(e for e in a if e.name.endswith('.sigmf-data'))
fs=int(meta['global']['core:sample_rate']);ctr=int(meta['captures'][0]['core:frequency']);target=434475000
assert fs==2048000 and meta['global']['core:datatype']=='ci16_le'
iq=np.memmap(src,mode='r',dtype='<i2',offset=data.offset_data,shape=(5*fs,2))
out=[]
for j in range(5):
    at=j*fs;buf=iq[at:at+fs].astype('f4')
    z=(buf[:,0]+1j*buf[:,1])*np.exp(-2j*np.pi*(target-ctr)*np.arange(at,at+fs)/fs).astype('c8')
    out.append(resample_poly(z,1,32))
z=sosfiltfilt(butter(7,6600,fs=64000,output='sos'),np.concatenate(out))
env=uniform_filter1d(abs(z)**2,80)
gate=binary_closing(env>(np.percentile(env,15)+np.percentile(env,80))/2,structure=np.ones(70))
edges=np.diff(np.r_[False,gate,False].astype(int));beg=np.flatnonzero(edges==1);end=np.flatnonzero(edges==-1)
keep=(end-beg>1600)&(end-beg<2850)&(beg>512)&(end<len(env)-512);beg,end=beg[keep],end[keep]
disc=np.angle(z[1:]*z[:-1].conj())*64000/(2*np.pi)
clock=np.convolve(np.clip(disc,-6500,6500),np.ones(7)/7,'same')
segments=np.array([clock[b+70:b+2320]**2 for b in beg])
segments-=segments.mean(axis=1)[:,None]
freq=np.fft.rfftfreq(65536,1/64000);power=abs(np.fft.rfft(segments*np.hanning(segments.shape[1]),65536,axis=1)).mean(axis=0)
band=(freq>3500)&(freq<10000);i=np.argmax(np.where(band,power,0))
print('full bursts',len(beg),'median width ms',np.median(end-beg)/64,'mean spacing ms',np.mean(np.diff(beg))/64,
      'clock Hz, independent 3.5–10 kHz search',round(freq[i],1))
