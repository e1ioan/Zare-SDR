#!/usr/bin/env python3
"""Reproducible simulated broadcast FM IQ from an existing real-MPX WAV fixture.
This checks WFM channel filtering / FM discriminator / native tap integration.
It is not an independent off-air RF validation and must never be represented as such.
"""
import math,struct,sys,wave
from pathlib import Path
inp=Path(sys.argv[1]);out=Path(sys.argv[2]); rate=int(sys.argv[3]) if len(sys.argv)>3 else 1024000
assert rate in (1024000,2048000,2000000)
with wave.open(str(inp),'rb') as wf:
    assert wf.getnchannels()==1 and wf.getsampwidth()==2 and wf.getframerate()==256000
    samples=struct.unpack('<%dh'%wf.getnframes(),wf.readframes(wf.getnframes()))
if rate == 2000000:
    phase = 0.0
    count = len(samples) * rate // 256000
    step = 2 * math.pi * 75000 / (32768 * rate)
    with out.open('wb') as f:
        block = bytearray()
        for i in range(count):
            phase += step * samples[i * 256000 // rate]
            block.extend(struct.pack('<hh', round(29500 * math.cos(phase)),
                                     round(29500 * math.sin(phase))))
            if len(block) >= 32768:
                f.write(block)
                block.clear()
        f.write(block)
    print(f"wrote {out} samples={count} rate={rate} format=CS16_LE")
    sys.exit(0)

phase=0.0
n=rate//256000
with out.open('wb') as f:
    block=bytearray()
    for v in samples:
        mpx=v/32768.0
        for j in range(n):
            phase += 2*math.pi*75000*mpx/rate
            block.extend((max(0,min(255,round(127.5+118*math.cos(phase)))),
                          max(0,min(255,round(127.5+118*math.sin(phase))))))
        if len(block)>32768:
            f.write(block);block.clear()
    f.write(block)
print(f"wrote {out} samples={len(samples)*n} rate={rate}")
