#!/usr/bin/env python3
"""Original synthetic TMS/IPv4 fixtures; Python stdlib checksum oracle, NOT RF.
FEC/slot coding is provided separately by pinned MMDVMHost in data_test.cpp.
"""
import binascii, json, struct, zlib
from pathlib import Path

def checksum(p):
    if len(p)%2:p+=b'\0'
    s=sum(struct.unpack('>'+str(len(p)//2)+'H',p))
    while s>>16:s=(s&65535)+(s>>16)
    return (~s)&65535

def packet_crc(p):
    assert len(p)%2==0
    # zlib reflects bits and uses all-ones initial/final XOR. Convert its
    # independent CRC primitive to ETSI's non-reflected, zero-initialized CRC.
    reverse=lambda v:int(f'{v:08b}'[::-1],2)
    q=bytes(reverse(p[i^1]) for i in range(len(p)))
    reflected=zlib.crc32(q,0xffffffff)^0xffffffff
    return int(f'{reflected:032b}'[::-1],2).to_bytes(4,'little')

def header_crc(p):
    return (binascii.crc_hqx(p,0)^0xffff^0xcccc).to_bytes(2,'big')

def make(text='DATA TEST 001',mode='valid',seq=2,private=False,opcode=0xa0):
    body=text.encode('utf-16le')
    if mode=='bad-unicode':body=b'\0\xd8'
    if mode=='empty-text':body=b''
    if mode=='interior-nul':body=b'A\0\0\0B\0'
    if mode=='double-nul':body+=b'\0\0'
    if mode=='odd-text':body=body[:-1]
    ending=b'' if mode=='length-delimited' else b'\0\0'
    tms=bytes([opcode,0])+bytes([0x80|seq,4])+b'\r\0\n\0'+body+ending
    tms=struct.pack('>H',len(tms))+tms
    if mode=='bad-tms-length':tms=b'\0\1'+tms[2:]
    if mode=='unknown-tms':tms=tms[:2]+b'\xbf'+tms[3:]
    src=bytes([12,0,48,57]);dst=bytes([12 if private else 225,0,212,49]) # 12345 -> group 54321
    udp=struct.pack('>HHHH',4007,4007,len(tms)+8,0)+tms
    c=checksum(src+dst+b'\0\x11'+struct.pack('>H',len(udp))+udp)
    if mode=='bad-udp':c^=1
    if mode=='zero-udp':c=0
    udp=udp[:6]+struct.pack('>H',c or (0 if mode=='zero-udp' else 65535))+udp[8:]
    ip=struct.pack('>BBHHHBBH',0x45,0,len(udp)+20,seq,0,64,17,0)+src+dst
    c=checksum(ip)^(1 if mode=='bad-ip' else 0)
    ip=ip[:10]+struct.pack('>H',c)+ip[12:]+udp
    pad=(-len(ip)-4)%12
    payload=ip+bytes(pad)
    if mode=='bad-padding' and pad:payload=payload[:-1]+b'\x01'
    payload+=packet_crc(payload)
    if mode=='bad-packet-crc':payload=payload[:-1]+bytes([payload[-1]^1])
    h=bytes([(0x02 if private else 0x82)|((pad>>4)<<4),0x40|(pad&15),0,212,49,0,48,57,0x80|len(payload)//12,0])
    if mode=='wrong-id':h=h[:7]+bytes([h[7]^1])+h[8:]
    if mode=='confirmed':h=bytes([h[0]|1])+h[1:]
    if mode=='extended':h=h[:1]+bytes([0x90|pad])+h[2:]
    if mode=='fragmented':h=h[:9]+b'\x01'
    if mode=='protected-udt':h=b'\x80\x04'+h[2:8]+b'\x00\x40'
    if mode=='bad-count':h=h[:8]+b'\x80'+h[9:]
    h+=header_crc(h)
    if mode=='bad-header-crc':h=h[:-1]+bytes([h[-1]^1])
    return h+payload

def generate(dest):
    dest=Path(dest);dest.mkdir(parents=True,exist_ok=True)
    modes=['valid','length-delimited','empty-text','interior-nul','double-nul','odd-text','bad-unicode','bad-tms-length','unknown-tms','bad-udp','zero-udp','bad-ip','bad-padding','bad-packet-crc','wrong-id','confirmed','extended','fragmented','protected-udt','bad-count','bad-header-crc']
    for mode in modes:(dest/(mode+'.bin')).write_bytes(make(mode=mode))
    # Private E0 differs only by ACK-request flag and destination addressing.
    for mode in modes:
        (dest/('private-'+mode+'.bin')).write_bytes(make(mode=mode,private=True,opcode=0xe0))
    for opcode in range(256):
        (dest/f'opcode-{opcode:02x}.bin').write_bytes(make(mode='length-delimited',private=True,opcode=opcode))
    (dest/'length-delimited-unicode.bin').write_bytes(make('Porto \u0219\u021b \U0001f4e1',mode='length-delimited'))
    (dest/'length-delimited-one.bin').write_bytes(make('A',mode='length-delimited'))
    # Block-boundary arithmetic follows packet lengths, not guessed RF bytes.
    for n,blocks in [(8,5),(9,5),(10,6),(12,6)]:
        packet=make('X'*n,mode='length-delimited')
        assert len(packet)//12-1==blocks
    (dest/'unicode.bin').write_bytes(make('Porto \u0219\u021b \U0001f4e1'))
    (dest/'long.bin').write_bytes(make('0123456789 '*12))
    from generate_short_data_vectors import generate_short
    generate_short(dest)
    from generate_gnss_vectors import generate_gnss
    generate_gnss(dest)
    # Fixed cross-language checksum vector; documented to expose order regressions.
    (dest/'crc-vector.json').write_text(json.dumps({'data':'0001020304050607','wireCrc':packet_crc(bytes(range(8))).hex()})+'\n')
if __name__=='__main__':
    import sys
    generate(sys.argv[1])
