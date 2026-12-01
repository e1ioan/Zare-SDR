#!/usr/bin/env python3
"""Generate owned synthetic OOK (not derived capture samples) for phone testing."""
from pathlib import Path
import argparse,struct,zipfile
r=Path(__file__).resolve().parents[2]
p=argparse.ArgumentParser();p.add_argument('output',type=Path);args=p.parse_args()
rate=1024000
# Chosen factual payload: WH2 device 42, +23.4 C, RH 55%. CRC-8 poly 0x31.
message=bytearray([0x42,0xa0,0xea,55]);crc=0
for value in message:
 crc^=value
 for _ in range(8):crc=((crc<<1)^0x31 if crc&128 else crc<<1)&255
message.append(crc)
bits=[(value>>(7-bit))&1 for value in bytes([255])+message for bit in range(8)]
segments=[(1000000,False)]
for bit in bits:segments.extend([(500 if bit else 1500,True),(1000,False)])
segments.append((1000000,False))
# Exact constant-I OOK around DC. No received data, randomness, scan or RF claim.
payload=b''.join(bytes([198 if high else 128,128])*round(us*rate/1000000) for us,high in segments)
header=struct.pack('>8siqiqq?iiii?i?i',b'ASDRIQ02',rate,433920000,-1,0,len(payload)//2,True,1,12500,10000,2800,False,-50,True,0)
assert len(header)==67
with zipfile.ZipFile(args.output,'w',zipfile.ZIP_DEFLATED) as z:
 z.writestr('ISM-synthetic-WH2-433920kHz.iq',header+payload)
 z.writestr('README.txt',f'''Synthetic ISM OOK correctness clip for the pooled Zare decoder.
Entirely generated from chosen fields; no captured RF samples.
Unzip, Library > menu > Import IQ, then item menu > Decode ISM sensors (IQ).
Clear ISM history, then replay once on the pooled decoder. Expect one Fineoffset-WH2 reading with
device ID 42, temperature +23.4 C, humidity 55%, integrity CRC8.
Data bytes {message.hex()}, with eight leading preamble bits. Synthetic epoch=0.
This short reference clip is a correctness check, not a sustained CPU benchmark.
Phone reception/performance must be tested separately. No transmissions occur.
Generator is included in matching source under tools/ism/make_phone_clip.py.
''')
 z.write(r/'LICENSE','GPL-3.0.txt')
print(args.output)
