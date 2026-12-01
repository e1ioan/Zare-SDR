#!/usr/bin/env python3
"""Independent upstream Golay TX and FSK modulation -> source IQ -> native pool modem."""
import argparse,subprocess,json,math,binascii,struct,hashlib,os
from pathlib import Path
import numpy as np
from scipy.signal import resample_poly
p=argparse.ArgumentParser();p.add_argument('--work',type=Path,required=True);p.add_argument('--upstream',type=Path,required=True);p.add_argument('--matrix-fixtures',action='store_true',help='Export upstream clean complex samples and expected packets for the declared-rate matrix');p.add_argument('--sanitize',action='store_true');a=p.parse_args()
r=Path(__file__).resolve().parents[2];w=a.work.resolve();w.mkdir(parents=True,exist_ok=True);u=a.upstream.resolve()
def run(c,**kw):
 print('+',' '.join(map(str,c)),flush=True);return subprocess.run(list(map(str,c)),check=True,**kw)
flags=['-O1','-g','-fsanitize=address,undefined','-fno-omit-frame-pointer'] if a.sanitize else ['-O3','-ffp-contract=off']
defs=['-DKISS_FFT_USE_ALLOCA','-DHORUS_L2_RX','-DINTERLEAVER','-DSCRAMBLER']
objects=[]
for f in ['fsk','kiss_fft','golay23','horus_l2','horus_api']:
 o=w/(f+'.o');objects.append(o);run(['gcc',*flags,*defs,'-include',r/'native/horus/symbols.h','-c',r/f'native/horus/vendor/{f}.c','-o',o])
run(['g++','-std=c++17',*flags,*([] if a.sanitize else ['-DCHECK_ALLOCATIONS','-Wl,--wrap=malloc,--wrap=calloc,--wrap=realloc,--wrap=free']),r/'tools/balloon/horus_test.cpp',r/'native/horus/horus_modem.cpp',*objects,'-lm','-o',w/'test'])
if not a.sanitize:run([w/'test','--failed-opens'])
wenet_objects=[]
for f in ['fsk','kiss_fft','mpdecode_core','phi0']:
 o=w/('wenet-'+f+'.o');wenet_objects.append(o);run(['gcc',*flags,'-DKISS_FFT_USE_ALLOCA','-c',r/f'native/wenet/vendor/{f}.c','-o',o])
run(['g++','-std=c++17',*flags,'-pthread',r/'tools/balloon/wenet_pool_test.cpp',r/'native/wenet/wenet_modem.cpp',r/'native/horus/horus_modem.cpp',r/'app/src/main/cpp/consumers/wenet_pool_consumer.cpp',r/'app/src/main/cpp/pool/iq_pool.cpp',*objects,*wenet_objects,'-lm','-o',w/'pool-test'])
run(['g++','-std=c++17',*flags,'-pthread',r/'tools/balloon/auto_cpu_test.cpp',r/'native/wenet/wenet_modem.cpp',r/'native/horus/horus_modem.cpp',r/'app/src/main/cpp/consumers/wenet_pool_consumer.cpp',r/'app/src/main/cpp/pool/iq_pool.cpp',*objects,*wenet_objects,'-lm','-o',w/'auto-cpu'])
run(['gcc','-O2',*defs,'-I'+str(u/'src'),r/'tools/balloon/horus_reference.c',*[u/f'src/{f}.c' for f in ['fsk','kiss_fft','golay23','horus_l2','horus_api']],'-lm','-o',w/'reference'])
results=[]
auto_cpu=[]
for version in [1,2]:
 payloads=[]
 for seq in range(3):
  raw=struct.pack('<'+('B' if version==1 else 'H')+'H3sffHBBbB',7 if version==1 else 513,seq,bytes([12,34,seq]),-34.0+seq*.001,138.0,1234,15,9,-12,170)
  if version==2:raw+=b'\x00'*9
  payloads.append(raw+struct.pack('<H',binascii.crc_hqx(raw,0xffff)))
 bad=bytearray(payloads[-1]);bad[3]^=1 # valid Golay encoding but invalid payload CRC
 (w/'payloads.bin').write_bytes(bytes([len(payloads[0])])+b''.join(payloads)+bad)
 run([w/'reference','encode',w/'payloads.bin',w/'coded.bin'])
 bits=np.r_[np.random.default_rng(44).integers(0,2,480,dtype=np.uint8),np.unpackbits(np.fromfile(w/'coded.bin',dtype=np.uint8)),np.random.default_rng(45).integers(0,2,960,dtype=np.uint8)]
 bits=np.pad(bits,(0,(-len(bits))%96));bits.tofile(w/'bits.bin')
 run([w/'reference','mod',w/'bits.bin',w/'mod.cf32'])
 low=np.fromfile(w/'mod.cf32',dtype=np.complex64);low*=np.exp(-2j*np.pi*.25*np.arange(len(low)))
 if a.matrix_fixtures:
  low.tofile(w/f'horus{version}.cf32')
  (w/f'horus{version}.expected').write_bytes(b''.join(payloads))
  continue
 for rate,cfo,snr,ppm,fade in [(2048000,0,80,0,False),(2000000,0,80,0,False),(2048000,900,-8,100,False),(2000000,-900,-8,-100,True)]:
  d=math.gcd(rate,48000);iq=resample_poly(low,rate//d,48000//d).astype(np.complex64)
  if ppm:
   pos=np.arange(0,len(iq),1+ppm*1e-6);t=np.arange(len(iq));iq=(np.interp(pos,t,iq.real)+1j*np.interp(pos,t,iq.imag)).astype(np.complex64)
  iq*=np.exp(2j*np.pi*cfo*np.arange(len(iq))/rate)
  if fade:iq[len(iq)//2:len(iq)//2+rate//50]*=.01
  rng=np.random.default_rng(313);sigma=math.sqrt(float(np.mean(abs(iq)**2))/10**(snr/10)/2)
  iq+=(rng.normal(0,sigma,len(iq))+1j*rng.normal(0,sigma,len(iq))).astype(np.complex64)
  iq.tofile(w/'iq.cf32')
  ref=resample_poly(iq,48000//d,rate//d).astype(np.complex64);ref*=np.exp(2j*np.pi*.25*np.arange(len(ref)))
  ref.view(np.float32)[:] = np.clip(ref.view(np.float32)*12000,-32767,32767)
  ref.view(np.float32).astype('<i2').tofile(w/'ref.cs16')
  run([w/'reference','demod',w/'ref.cs16',w/'ref.txt'])
  run([w/'test',rate,w/'iq.cf32',w/'out.bin','unused'],env=dict(os.environ,ASAN_OPTIONS='detect_leaks=0:halt_on_error=1',UBSAN_OPTIONS='halt_on_error=1'))
  data=(w/'out.bin').read_bytes();packets=[data[i:i+data[i+255]] for i in range(0,len(data),256)];reference=[bytes.fromhex(x) for x in (w/'ref.txt').read_text().splitlines()]
  assert all(x in payloads for x in packets) and len(set(packets))==len(packets),(version,rate,packets)
  assert packets==reference,(version,rate,len(packets),len(reference))
  if snr==80:assert packets==payloads
  if snr==80:
   for encoding in ['cu8','cs16']:
    run([w/'pool-test','horus',rate,encoding,w/'iq.cf32',w/'pool.bin'],env=dict(os.environ,ASAN_OPTIONS='detect_leaks=0:halt_on_error=1',UBSAN_OPTIONS='halt_on_error=1'))
    assert (w/'pool.bin').read_bytes()==data
    run([w/'pool-test','auto-horus',rate,encoding,w/'iq.cf32',w/'auto-pool.bin'],env=dict(os.environ,ASAN_OPTIONS='detect_leaks=0:halt_on_error=1',UBSAN_OPTIONS='halt_on_error=1'))
    assert (w/'auto-pool.bin').read_bytes()==data
   result=run([w/'auto-cpu',rate,2,w/'iq.cf32'],capture_output=True,text=True,env=dict(os.environ,ASAN_OPTIONS='detect_leaks=0:halt_on_error=1',UBSAN_OPTIONS='halt_on_error=1'))
   auto_cpu.append(dict(version=version,**json.loads(result.stdout)));(w/'auto-cpu.json').write_text(json.dumps(auto_cpu,indent=2)+'\n')
  results.append(dict(version=version,rate=rate,cfo=cfo,snr=snr,ppm=ppm,fade=fade,recovered=len(packets),reference=len(reference)))
  (w/'results.json').write_text(json.dumps(results,indent=2)+'\n')
print('PASS',len(results),'independent Horus IQ cases',flush=True)
