#!/usr/bin/env python3
"""Build Auto guard tests; generate upstream Wenet CRC-invalid and sync-only IQ.
Prerequisite: run_wenet_tests.py --work W (supplies pinned upstream TX and oracle).
No external fixtures or downloads; SOURCE-rate IQ, both Wenet profiles.
"""
import argparse,ast,binascii,ctypes,json,math,os,subprocess
from pathlib import Path
import numpy as np
from scipy.signal import resample_poly
p=argparse.ArgumentParser();p.add_argument('--work',type=Path,required=True);p.add_argument('--wenet-work',type=Path,required=True);p.add_argument('--sanitize',action='store_true');a=p.parse_args()
r=Path(__file__).resolve().parents[2];w=a.work.resolve();w.mkdir(parents=True,exist_ok=True);u=a.wenet_work.resolve();up=u/'upstream'
flags=['-O1','-g','-fsanitize=address,undefined','-fno-omit-frame-pointer'] if a.sanitize else ['-O3','-ffp-contract=off']
env=dict(os.environ,ASAN_OPTIONS='detect_leaks=0:halt_on_error=1',UBSAN_OPTIONS='halt_on_error=1')
def run(cmd,**kw):
 print('+',*map(str,cmd),flush=True);return subprocess.run(list(map(str,cmd)),check=True,env=env,**kw)
objects=[]
for family,files in [('wenet',['fsk','kiss_fft','mpdecode_core','phi0']),('horus',['fsk','kiss_fft','golay23','horus_l2','horus_api'])]:
 for f in files:
  o=w/f'{family}-{f}.o';objects.append(o)
  defs=['-include',r/'native/horus/symbols.h','-DHORUS_L2_RX','-DINTERLEAVER','-DSCRAMBLER'] if family=='horus' else []
  run(['gcc',*flags,'-DKISS_FFT_USE_ALLOCA',*defs,'-c',r/f'native/{family}/vendor/{f}.c','-o',o])
run(['g++','-std=c++17',*flags,'-pthread',*([] if a.sanitize else ['-DCHECK_ALLOCATIONS','-Wl,--wrap=malloc,--wrap=calloc,--wrap=realloc']),r/'tools/balloon/auto_guard_test.cpp',r/'native/wenet/wenet_modem.cpp',r/'native/horus/horus_modem.cpp',r/'app/src/main/cpp/consumers/wenet_pool_consumer.cpp',r/'app/src/main/cpp/pool/iq_pool.cpp',*objects,'-lm','-o',w/'guard'])
lib=ctypes.CDLL(str(u/'tx.so'));lib.encode.argtypes=[ctypes.c_void_p,ctypes.c_void_p]
def ldpc_encode(data):
 bits=np.unpackbits(np.frombuffer(data,dtype=np.uint8));parity=np.zeros(516,dtype=np.uint8);lib.encode(bits.ctypes.data,parity.ctypes.data);return np.packbits(parity).tobytes()
def method(file,cls,name):
 import struct
 tree=ast.parse(file.read_text());c=next(x for x in tree.body if isinstance(x,ast.ClassDef) and x.name==cls);fn=next(x for x in c.body if isinstance(x,ast.FunctionDef) and x.name==name)
 env={'struct':struct,'ldpc_encode':ldpc_encode};exec(compile(ast.fix_missing_locations(ast.Module(body=[fn],type_ignores=[])),str(file),'exec'),env);return env[name]
frame=method(up/'tx/PacketTX.py','PacketTX','frame_packet');scramble=method(up/'tx/radio_wrappers.py','RFM98W_I2S','scramble')
class Radio:
 def __init__(self,v2):self.v2=v2
 def scramble(self,b):return scramble(self,b) if self.v2 else b
class Tx:
 payload_length=256;preamble=b'\x55'*16;unique_word=b'\xab\xcd\xef\x01'
 def __init__(self,v2,bad):self.radio=Radio(v2);self.crc16=lambda b:binascii.crc_hqx(b,0xffff)^(1 if bad else 0)
for profile,fs in [(0,1152000),(1,960000)]:
 for kind in ['valid','bad-crc','sync']:
  tx=Tx(profile==1,kind=='bad-crc');payload=bytes([0,4,0,1])+b'TEST'+bytes(248)
  raw=b''.join(frame(tx,payload,fec=True) for _ in range(8)) if kind!='sync' else b'\x55'*16+tx.unique_word
  octets=np.frombuffer(raw,dtype=np.uint8)
  bits=np.unpackbits(octets) if profile==1 else np.column_stack([np.zeros(len(octets),dtype=np.uint8),np.unpackbits(octets[:,None],axis=1)[:,::-1],np.ones(len(octets),dtype=np.uint8)]).ravel()
  bits=np.r_[np.random.default_rng(17018).integers(0,2,12000,dtype=np.uint8),bits,np.tile([0,1],2400).astype(np.uint8)];bits=np.pad(bits,(0,(-len(bits))%48));bits.tofile(w/'bits.bin')
  run([u/'reference','mod',fs,w/'bits.bin',w/'mod.cf32'])
  iq=np.fromfile(w/'mod.cf32',dtype=np.complex64);iq*=np.exp(-2j*np.pi*.25*np.arange(len(iq)));d=math.gcd(2000000,fs)
  iq=resample_poly(iq,2000000//d,fs//d).astype(np.complex64);iq.tofile(w/f'{profile}-{kind}.cf32')
  if kind!='valid':run([w/'guard',2000000,-1,w/f'{profile}-{kind}.cf32',w/f'{profile}-{kind}.cf32'])
 run([w/'guard',2000000,profile,w/f'{profile}-valid.cf32',w/f'{profile}-bad-crc.cf32'])
(w/'results.json').write_text(json.dumps({'passed':6,'checks':['Classic/v2 bad CRC','Classic/v2 sync only','Classic/v2 exact timeout and reacquisition'],'sanitizers':a.sanitize,'leak_detection':False if a.sanitize else None},indent=2)+'\n')
