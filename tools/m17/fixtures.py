"""Independent transmitter. Inputs are the two pinned *upstream* host builds."""
import argparse
import ctypes as C
import hashlib
import json
import subprocess
from pathlib import Path
import numpy as np

parser = argparse.ArgumentParser()
parser.add_argument("libm17", type=Path)
parser.add_argument("codec2_bin", type=Path)
parser.add_argument("out", type=Path)
args = parser.parse_args()
args.out.mkdir(exist_ok=True, parents=True)
tx = C.CDLL(str(args.libm17.resolve()))
u8 = C.c_ubyte
tx.CRC_M17.restype = C.c_uint16
tx.set_LSF_meta_position.argtypes = [C.c_void_p, u8, u8, C.c_float, C.c_float,
                                     u8, C.c_float, C.c_uint16, C.c_float, C.c_float]
message = b"\x05ZARE M17 Porto - independent SMS fixture\x00"
frames = 12
# Synthetic voiced harmonics, amplitude modulated; no recorded or derived human speech.
t = np.arange(320 * frames) / 8000
phase = 2*np.pi*(125*t+30*t*t)
audio = np.int16(7200*(.7+.3*np.sin(2*np.pi*6*t))*(np.sin(phase)+.35*np.sin(2*phase)))
audio.astype('<i2').tofile(args.out/'source.raw')

def codec(cmd, *params):
    subprocess.run([str(args.codec2_bin.resolve()/cmd), *map(str, params)], check=True)

def lsf(typ, valid=15):
    buf = (u8*30)()
    assert tx.set_LSF(buf, b"YO2ZAR", b"@ALL", (7<<7) | (1<<5) | typ, None) == 0
    tx.set_LSF_meta_position(buf, 1, 2, 41.15, -8.61, valid, 120.5, 273, 37, 8)
    return buf

def frame(link, kind, data=b'', index=0, seq=0):
    out = (C.c_int8*192)()
    assert tx.gen_frame_i8(out, data, kind, link, index, seq) == 0
    return bytes(out)

def corrupt_lich(symbols, count):
    # Flip bits in the first 24-bit Golay word, through the on-air QPP.
    values = np.frombuffer(symbols, dtype=np.int8).copy()
    levels = [1, 3, -1, -3]
    for i in range(368):
        if (45*i+92*i*i)%368 < count:
            at=8+i//2
            values[at]=levels[levels.index(values[at]) ^ (2 if i%2==0 else 1)]
    return values.tobytes()

def eot():
    out = (C.c_int8*192)()
    tx.gen_eot_i8(out, C.byref(C.c_uint32()))
    return bytes(out)

preamble = bytes([3,253])*96
def save(name, body):
    (args.out/(name+'.sym')).write_bytes(preamble+b''.join(body)+eot())

for mode, typ in [(3200,5),(1600,7)]:
    name = str(mode)
    bits = args.out/(name+'.bits')
    codec('c2enc',name,args.out/'source.raw',bits)
    codec('c2dec',name,bits,args.out/(name+'.pcm'))
    data = bits.read_bytes()
    link = lsf(typ)
    chunks = [data[i:i+16] for i in range(0,len(data),16)] if mode==3200 else [
        data[i:i+8]+bytes(range(i,i+8)) for i in range(0,len(data),8)]
    stream = [frame(link,1,b,i%6,i | (0x8000 if i==frames-1 else 0)) for i,b in enumerate(chunks)]
    save(name, [frame(link,0),*stream])
    (args.out/(name+'.lsf')).write_bytes(bytes(link))
    if mode==3200:
        updated = lsf(typ)
        tx.set_LSF_meta_position(updated,1,2,0,0,8,0,0,0,0)
        save('metaupdate',[frame(link,0),*stream[:6],
             *[frame(updated,1,chunks[i],i%6,i|(0x8000 if i==11 else 0)) for i in range(6,12)]])
        save('late',stream)
        save('golay3',[corrupt_lich(f,3) for f in stream])
        save('golay4',[corrupt_lich(f,4) for f in stream])
        unknown = lsf(7|24)
        save('encryptedmixed',[frame(unknown,0),frame(unknown,1,chunks[0],0,0)])
        save('missing',stream[1:5])
        save('conflict',[*stream[:3],stream[1],*stream[3:6]])
        encrypted = lsf(typ|8)
        save('privacy',[frame(link,0),stream[0],frame(encrypted,0),frame(encrypted,1,chunks[0],0,0),
                        frame(link,0),stream[0]])
        signed = lsf(typ|0x800)
        save('signed',[frame(signed,0),frame(signed,1,chunks[0],0,0),
                       *[frame(signed,1,chunks[1],(i+1)%6,n)
                         for i,n in enumerate([0x7ffb,0x7ffc,0x7ffd,0x7ffe,0xffff])]])
        link[28] ^= 4
        save('badlsf',[frame(link,0),*stream[:4]])

def packet(name, data, fault=None, valid=15):
    link = lsf(0, valid)
    if name=='zero':
        tx.set_LSF_meta_position(link,1,2,0,0,8,0,0,0,0)
    if name=='noidentity':
        link[6:12] = [255]*6
        tx.update_LSF_CRC(link)
    if name=='range':
        link[17:20] = [128,0,0]
        tx.update_LSF_CRC(link)
    crc = tx.CRC_M17(data,len(data)) ^ (1 if fault=='crc' else 0)
    wire = data+crc.to_bytes(2,'big')
    blocks = []
    for n,i in enumerate(range(0,len(wire),25)):
        part = wire[i:i+25]
        control = (0x80|(len(part)<<2)) if i+25>=len(wire) else n<<2
        blocks.append(frame(link,2,part.ljust(25,b'\0')+bytes([control])))
    if fault=='truncate': blocks.pop()
    if fault=='order': blocks[0],blocks[1] = blocks[1],blocks[0]
    save(name,[frame(link,0),*blocks])
    (args.out/(name+'.application')).write_bytes(data)

packet('sms', message)
packet('badpacket',message,'crc')
packet('truncated',message,'truncate')
packet('maximum',b'\x7e'+bytes(range(256))*3+bytes(range(54)))
packet('order',b'\x7e'+bytes(range(96)),'order')
packet('nofix',message,valid=7)
packet('zero',message)
packet('range',message)
packet('noidentity',message)
packet('typed',b'\xc2\x81\x00\xff')
hashes = {p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(args.out.iterdir())
          if p.is_file() and p.suffix != '.json' and not p.name.startswith('opendmr')}
(args.out/'hashes.json').write_text(json.dumps(hashes,indent=2)+'\n')
