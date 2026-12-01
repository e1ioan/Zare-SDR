#!/usr/bin/env python3
"""Supplemental Zare MPX regression generator (NOT an independent oracle).
RDS offset/checkword encoding; the old D/C-prime table repeated the Kotlin bug.
Use generate_independent.py / PiFmRds for independent conformance evidence.
Generated separately from Kotlin
and with explicit fixed expected PI/PS/RT/PTY/TP/TA. No decoder code imported.
Writes 256 kHz mono 16-bit WAV and expected.json. Deterministic.
"""
import argparse, json, math, struct, wave
from pathlib import Path
import numpy as np

GENERATOR = 0x5B9
BLOCK_OFFSETS = (0x0FC, 0x198, 0x168, 0x1B4, 0x350)
PI = 0xD3C2
PS = "TEST FM "
RT = "HELLO FROM ZARE RDS\r"
PTY = 10
TP, TA = True, False

def word_bits(value, offset):
    payload = (value & 65535) << 10
    synd = payload
    # independent polynomial long division (high-degree first)
    for degree in range(25, 9, -1):
        if synd & (1 << degree):
            synd ^= GENERATOR << (degree - 10)
    frame = payload | ((synd & 1023) ^ BLOCK_OFFSETS[offset])
    return [(frame >> shift) & 1 for shift in range(25, -1, -1)]

def group(b, c, d):
    return sum((word_bits(word, off) for word, off in
                ((PI, 0), (b, 1), (c, 4 if b & 0x0800 else 2), (d, 3))), [])

def groups():
    out=[]
    for repetition in range(4):
        for j in range(4):
            d=(ord(PS[2*j])<<8)|ord(PS[2*j+1])
            out.extend(group(0x0400 | (PTY << 5) | ((1 if TA else 0)<<4) | j, 0, d))
        for j in range((len(RT)+3)//4):
            chars=RT[j*4:j*4+4].ljust(4,' ')
            out.extend(group(0x2000 | (int(TP)<<10) | (PTY<<5) | j,
                             (ord(chars[0])<<8)|ord(chars[1]),
                             (ord(chars[2])<<8)|ord(chars[3])))
    return out

def make(out_dir, rate, snr_db, ppm, carrier_offset=0.0, seed=12345):
    bits=np.array(groups(),dtype=np.uint8)
    sps = rate / 1187.5
    duration = len(bits)*sps/(1+ppm/1e6)
    times=np.arange(int(math.ceil(duration)),dtype=np.float64)
    pos=times*(1+ppm/1e6)/sps
    indexes=np.minimum(np.floor(pos).astype(np.int64),len(bits)-1)
    differential=np.where(bits==1,-1,1).cumprod(dtype=np.int32)
    signs=differential[indexes]
    signs=signs*np.where((pos-indexes)<0.5,1,-1)
    rds=0.13*signs*np.cos(2*math.pi*(57000+carrier_offset)*times/rate)
    pilot=0.11*np.sin(2*math.pi*19000*times/rate)
    voice=0.24*np.sin(2*math.pi*1133*times/rate)+0.075*np.cos(2*math.pi*317*times/rate)
    stereo=0.04*np.sin(2*math.pi*38000*times/rate)*np.sin(2*math.pi*600*times/rate)
    samples=rds+pilot+voice+stereo
    if math.isfinite(snr_db):
        rng=np.random.default_rng(seed)
        samples+=rng.normal(0,0.13/(10**(snr_db/20)),samples.size)
    samples=np.clip(samples,-1,1)
    out_dir.mkdir(parents=True,exist_ok=True)
    path=out_dir/f"mpx_{rate}_snr{snr_db:g}_ppm{ppm:g}_offset{carrier_offset:g}.wav"
    with wave.open(str(path),'wb') as wav:
        wav.setnchannels(1); wav.setsampwidth(2); wav.setframerate(rate)
        wav.writeframes((samples*32767).astype('<i2').tobytes())
    expected={"kind":"independently scripted synthetic FM MPX, NOT off-air",
        "rate_hz":rate,"rds_carrier_hz":57000+carrier_offset,"symbols_per_second":1187.5,
        "pi_hex":"D3C2","ps":PS.strip(),"rt":RT.strip(),"pty":PTY,"tp":TP,"ta":TA,
        "snr_db":snr_db,"sample_clock_ppm":ppm,"rng_seed":seed,
        "generator":"tools/rds/generate_mpx_fixture.py", "wav_file":path.name}
    (out_dir/(path.stem+'.json')).write_text(json.dumps(expected,indent=2)+'\n')
    print(path, 'groups',len(bits)//104, 'samples',len(samples))
if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--out',default='core/src/test/resources/decoders/rds')
    p.add_argument('--rate',type=int,choices=(171000,256000),default=256000)
    p.add_argument('--snr-db',type=float,default=30)
    p.add_argument('--ppm',type=float,default=0)
    p.add_argument('--carrier-offset',type=float,default=0)
    a=p.parse_args();make(Path(a.out),a.rate,a.snr_db,a.ppm,a.carrier_offset)
