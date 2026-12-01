#!/usr/bin/env python3
"""Supplemental synthesized RF, independent external frames as payload.
Original IQ is CU8 at the declared rate; GFSK generated at that true rate.
No local encoder is used to establish protocol/CRC/FEC correctness.
"""
from pathlib import Path
import numpy as np
from scipy.ndimage import gaussian_filter1d
ROOT=Path(__file__).resolve().parents[2];DEST=ROOT/'core/src/test/resources/decoders/rs41'
MASK=bytes.fromhex('96833e51b14908983205590ef944c6262160c2ea795d6da15469470cdce85cf1f776827f0799a22c937c3063f5102e61d0bcb4b606aaf423786e3baebf7b4cc1')
def synth(rate,impaired=False):
 frames=[bytes.fromhex(x) for x in (DEST/'published.hex').read_text().splitlines()]
 bits=[]
 for b in frames:
  w=bytes(v^MASK[i%64] for i,v in enumerate(b));bits.append(np.array([(v>>j)&1 for v in w for j in range(8)]))
 starts=[.1,1.1];end=starts[1]+len(bits[1])/4800+.1
 n=int(end*rate);time=(np.arange(n)+.37)/rate*(1.00003 if impaired else 1)
 symbols=np.zeros(n)
 for begin,b in zip(starts,bits):
  idx=np.floor((time-begin)*4800).astype(int);valid=(idx>=0)&(idx<len(b));symbols[valid]=b[idx[valid]]*2-1
 # Smooth transitions, sigma giving approximately BT=0.5 NRZ GFSK.
 symbols=gaussian_filter1d(symbols,rate/4800*.19)
 offset=1800 if impaired else 0
 phase=np.cumsum((symbols*2400+offset)*(2*np.pi/rate))
 rng=np.random.default_rng(4100+rate)
 iq=np.column_stack((np.cos(phase),np.sin(phase)))*70
 if impaired:iq+=rng.normal(0,7,iq.shape)
 return np.clip(np.rint(iq+127.5),0,255).astype(np.uint8).tobytes()
def main():
 for rate,imp in [(1024000,False),(2048000,False),(1024000,True)]:
  name=f'{"impaired" if imp else "clean"}-{rate}.cu8';(DEST/name).write_bytes(synth(rate,imp))
if __name__=='__main__':main()
