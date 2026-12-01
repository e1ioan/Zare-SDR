#!/usr/bin/env python3
"""Horus valid-Golay/invalid-CRC cannot acquire/refresh Auto, including re-search.
Prerequisites: run_horus_tests.py and run_auto_guards.py work directories.
"""
import argparse,subprocess,math,json,os
from pathlib import Path
import numpy as np
from scipy.signal import resample_poly
p=argparse.ArgumentParser();p.add_argument('--work',type=Path,required=True);p.add_argument('--horus-work',type=Path,required=True);p.add_argument('--guard-work',type=Path,required=True);a=p.parse_args()
w=a.work.resolve();w.mkdir(parents=True,exist_ok=True);h=a.horus_work.resolve();g=a.guard_work.resolve()
def run(c):print('+',*map(str,c),flush=True);subprocess.run(list(map(str,c)),check=True,env=dict(os.environ,ASAN_OPTIONS='detect_leaks=0:halt_on_error=1',UBSAN_OPTIONS='halt_on_error=1'))
# Last upstream-generated test batch contains three valid v2 packets and an
# intentionally CRC-invalid packet, all encoded with correct Golay parity.
payloads=(h/'payloads.bin').read_bytes();length=payloads[0]
assert length==32 and len(payloads)==1+4*length
(w/'invalid.bin').write_bytes(bytes([length])+payloads[-length:])
run([h/'reference','encode',w/'invalid.bin',w/'coded.bin'])
bits=np.r_[np.random.default_rng(44).integers(0,2,480,dtype=np.uint8),np.unpackbits(np.fromfile(w/'coded.bin',dtype=np.uint8)),np.random.default_rng(45).integers(0,2,480,dtype=np.uint8)]
bits=np.pad(bits,(0,(-len(bits))%96));bits.tofile(w/'bits.bin');run([h/'reference','mod',w/'bits.bin',w/'mod.cf32'])
low=np.fromfile(w/'mod.cf32',dtype=np.complex64);low*=np.exp(-2j*np.pi*.25*np.arange(len(low)));d=math.gcd(2000000,48000)
resample_poly(low,2000000//d,48000//d).astype(np.complex64).tofile(w/'invalid.cf32')
run([g/'guard',2000000,-1,w/'invalid.cf32',w/'invalid.cf32'])
run([g/'guard',2000000,2,h/'iq.cf32',w/'invalid.cf32'])
(w/'results.json').write_text(json.dumps({'passed':2,'checks':['Horus Golay valid CRC invalid cannot acquire','Horus invalid cannot refresh; exact timeout, reacquisition, retire/source gates']},indent=2)+'\n')
