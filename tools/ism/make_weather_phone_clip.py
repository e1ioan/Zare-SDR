#!/usr/bin/env python3
"""Generate a synthetic 868.300 MHz WH1080 OOK phone replay ZIP (no captured IQ)."""
import argparse
from pathlib import Path
import struct
import zipfile


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("output",type=Path)
    a=p.parse_args()
    root=Path(__file__).resolve().parents[2]
    rate,center=1024000,868300000
    # ID 42, 23.4 C, 55% RH, avg wind 0.68 m/s, gust 1.70 m/s,
    # total rainfall 12.3 mm, 68 degrees, battery OK.
    fields=bytearray([0xa2,0xa2,0x7a,55,2,5,0,41,3])
    crc=0
    for v in fields:
        crc ^= v
        for _ in range(8):
            crc=((crc<<1)^(0x31 if crc&128 else 0))&255
    fields.append(crc)
    segments=[(1000000,False)]
    for v in bytes([255])+fields:
        for bit in range(7,-1,-1):
            segments += [(544 if v&(1<<bit) else 1524,True),(1036,False)]
    segments.append((1000000,False))
    payload=b"".join(bytes([198 if hi else 128,128])*round(us*rate/1000000)
                    for us,hi in segments)
    header=struct.pack(">8siqiqq?iiii?i?i",b"ASDRIQ02",rate,center,-1,0,len(payload)//2,
                       True,1,12500,10000,2800,False,-50,True,0)
    assert len(header)==67
    with zipfile.ZipFile(a.output,"w",zipfile.ZIP_DEFLATED) as z:
        z.writestr("ISM-synthetic-WH1080-868300kHz.iq",header+payload)
        z.writestr("README.txt","""Entirely generated OOK packet, no received RF or transmissions.
Import the .iq file into Zare Library, clear ISM history, and select Decode ISM sensors (IQ).
Expect one Fineoffset-WHx080, ID 42, 23.4 C, 55% RH, battery OK,
average wind 0.68 m/s, gust 1.70 m/s, direction 68 degrees, total rain 12.3 mm.
CRC8 verified. Hardware center metadata 868.300 MHz, original rate 1.024 MS/s.
Check that no old 433 MHz sensor record receives these fields.
This is a phone replay correctness check, not live RF/thermal acceptance.
""")
        z.write(root/"LICENSE","GPL-3.0.txt")


if __name__=="__main__":
    main()
