"""Independent pulse shaping and complex FM. SNR is wideband complex signal/noise power."""
import numpy as np
from scipy.signal import upfirdn
def iq(symbols,rate,offset=0,cfo=0,snr=None,seed=1729,noise_only=False):
    t=np.arange(-40,41)/10
    beta=.5
    with np.errstate(divide='ignore',invalid='ignore'):
        h=(np.sin(np.pi*t*(1-beta))+4*beta*t*np.cos(np.pi*t*(1+beta)))/(np.pi*t*(1-(4*beta*t)**2))
    h[t==0]=1-beta+4*beta/np.pi
    h[np.abs(t)==.5]=beta/np.sqrt(2)*(1+2/np.pi)
    hz=upfirdn(h,symbols,up=10)*800
    x=np.arange(int(len(hz)*rate/48000))*48000/rate
    phase=np.cumsum(np.interp(x,np.arange(len(hz)),hz)+offset+cfo)*(2*np.pi/rate)
    z=.53*np.exp(1j*phase)
    if noise_only: z[:]=0
    if snr is not None:
        rng=np.random.default_rng(seed)
        z+=.53*10**(-snr/20)/np.sqrt(2)*(rng.standard_normal(x.size)+1j*rng.standard_normal(x.size))
    return z
def wire(z,fmt):
    a=np.column_stack((z.real,z.imag))
    if fmt=='cf32': return a.astype('<f4').tobytes()
    if fmt=='cu8': return np.uint8(np.clip(np.rint(127.5*a+127.5),0,255)).tobytes()
    return np.clip(np.rint(32768*a),-32768,32767).astype('<i2').tobytes()
