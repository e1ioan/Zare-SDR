#!/usr/bin/env python3
"""Pinned upstream TX framing, LDPC encoder, FSK modulator and RX oracle."""
import argparse,ast,binascii,ctypes,hashlib,json,math,os,struct,subprocess,tarfile
from pathlib import Path
import numpy as np
from scipy.signal import resample_poly
p=argparse.ArgumentParser();p.add_argument('--work',type=Path,required=True);p.add_argument('--upstream',type=Path);p.add_argument('--matrix-fixtures',action='store_true',help='Export upstream clean complex samples and expected packets for the declared-rate matrix');p.add_argument('--sanitize',action='store_true');args=p.parse_args()
root=Path(__file__).resolve().parents[2];work=args.work.resolve();work.mkdir(parents=True,exist_ok=True);up=args.upstream.resolve() if args.upstream else work/'upstream'
pin=json.loads((root/'native/wenet/PINNED.json').read_text())
assert hashlib.sha256((root/pin['archive']).read_bytes()).hexdigest()==pin['archive_sha256']
if not args.upstream:
    up.mkdir(exist_ok=True)
    with tarfile.open(root/'tools/balloon/wenet-upstream-bb97d2c0.tar.gz') as archive:
        archive.extractall(up,filter='data')
for item in pin['files']:
    if item['file']=='COPYING.LESSER':continue
    path=up/'LICENSE.txt' if item['file']=='COPYING' else up/'src'/item['file']
    assert hashlib.sha256(path.read_bytes()).hexdigest()==item['upstream_sha256'],path
    local=root/'native/wenet/vendor'/item['file']
    assert hashlib.sha256(local.read_bytes()).hexdigest()==item['local_sha256'],local
def run(cmd,**kwargs):
    print('+',' '.join(map(str,cmd)),flush=True)
    try:return subprocess.run(list(map(str,cmd)),check=True,**kwargs)
    except subprocess.CalledProcessError as error:
        if error.stderr:print(error.stderr,flush=True)
        raise
flags=['-O1','-g','-fsanitize=address,undefined','-fno-omit-frame-pointer'] if args.sanitize else ['-O3','-ffp-contract=off']
objects=[]
for f in ['fsk','kiss_fft','mpdecode_core','phi0']:
    out=work/(f+'.o');objects.append(out)
    run(['gcc',*flags,'-DKISS_FFT_USE_ALLOCA','-c',root/f'native/wenet/vendor/{f}.c','-o',out])
run(['g++','-std=c++17',*flags,root/'tools/balloon/wenet_test.cpp',root/'native/wenet/wenet_modem.cpp',*objects,'-lm','-o',work/'test'])
horus_objects=[]
for f in ['fsk','kiss_fft','golay23','horus_l2','horus_api']:
    obj=work/('horus-'+f+'.o');horus_objects.append(obj)
    run(['gcc',*flags,'-DKISS_FFT_USE_ALLOCA','-DHORUS_L2_RX','-DINTERLEAVER','-DSCRAMBLER','-include',root/'native/horus/symbols.h','-c',root/f'native/horus/vendor/{f}.c','-o',obj])
run(['g++','-std=c++17',*flags,'-pthread',root/'tools/balloon/wenet_pool_test.cpp',root/'native/wenet/wenet_modem.cpp',root/'app/src/main/cpp/consumers/wenet_pool_consumer.cpp',root/'app/src/main/cpp/pool/iq_pool.cpp',root/'native/horus/horus_modem.cpp',*horus_objects,*objects,'-lm','-o',work/'pool-test'])
run(['g++','-std=c++17',*flags,'-pthread',root/'tools/balloon/auto_cpu_test.cpp',root/'native/wenet/wenet_modem.cpp',root/'app/src/main/cpp/consumers/wenet_pool_consumer.cpp',root/'app/src/main/cpp/pool/iq_pool.cpp',root/'native/horus/horus_modem.cpp',*horus_objects,*objects,'-lm','-o',work/'auto-cpu'])
run(['g++','-std=c++17',*flags,root/'tools/balloon/discovery_test.cpp','-o',work/'discovery-test'])
run([work/'discovery-test'],env=dict(os.environ,ASAN_OPTIONS='detect_leaks=0:halt_on_error=1',UBSAN_OPTIONS='halt_on_error=1'))
if not args.sanitize:
    run(['g++','-std=c++17','-O2',root/'tools/balloon/wenet_policy_test.cpp',root/'native/wenet/wenet_modem.cpp',*objects,'-lm','-Wl,--wrap=malloc,--wrap=calloc,--wrap=realloc','-o',work/'policy-test'])
run(['gcc','-O2','-I'+str(up/'src'),root/'tools/balloon/wenet_reference.c',up/'src/fsk.c',up/'src/kiss_fft.c','-lm','-o',work/'reference'])
for name in ['drs232_ldpc','wenet_ldpc']:
    run(['gcc','-O2',up/f'src/{name}.c',up/'src/mpdecode_core.c',up/'src/phi0.c','-lm','-o',work/name])
run(['gcc','-O2','-shared','-fPIC',up/'tx/ldpc_enc.c','-o',work/'tx.so'])
lib=ctypes.CDLL(str(work/'tx.so'));lib.encode.argtypes=[ctypes.c_void_p,ctypes.c_void_p]
def ldpc_encode(data):
    bits=np.unpackbits(np.frombuffer(data,dtype=np.uint8));parity=np.zeros(516,dtype=np.uint8)
    lib.encode(bits.ctypes.data,parity.ctypes.data)
    return np.packbits(parity).tobytes()
# Extract actual upstream method bodies; do not import radio hardware modules.
def method(file,cls,name):
    tree=ast.parse(file.read_text());c=next(x for x in tree.body if isinstance(x,ast.ClassDef) and x.name==cls)
    fn=next(x for x in c.body if isinstance(x,ast.FunctionDef) and x.name==name)
    mod=ast.fix_missing_locations(ast.Module(body=[fn],type_ignores=[]));env={'struct':struct,'ldpc_encode':ldpc_encode}
    exec(compile(mod,str(file),'exec'),env);return env[name]
frame=method(up/'tx/PacketTX.py','PacketTX','frame_packet')
scramble=method(up/'tx/radio_wrappers.py','RFM98W_I2S','scramble')
class Radio:
    def __init__(self,v2):self.v2=v2
    def scramble(self,data):return scramble(self,data) if self.v2 else data
class Tx:
    payload_length=256;preamble=b'\x55'*16;unique_word=b'\xab\xcd\xef\x01'
    crc16=staticmethod(lambda x:binascii.crc_hqx(x,0xffff))
    def __init__(self,v2):self.radio=Radio(v2)
env=dict(os.environ,ASAN_OPTIONS='detect_leaks=0:halt_on_error=1',UBSAN_OPTIONS='halt_on_error=1')
rng=np.random.default_rng(17017)
payloads=[bytes([i])+rng.integers(0,256,255,dtype=np.uint8).tobytes() for i in range(24)]
expected=b''.join(payloads);(work/'expected.bin').write_bytes(expected)
results=[]
auto_cpu=[]
for profile,fs in [('classic',1152000),('v2',960000)]:
    tx=Tx(profile=='v2')
    framed=b''.join(frame(tx,x,fec=True) for x in payloads)
    octets=np.frombuffer(framed,dtype=np.uint8)
    if profile=='classic':
        bits=np.column_stack([np.zeros(len(octets),dtype=np.uint8),np.unpackbits(octets[:,None],axis=1)[:,::-1],np.ones(len(octets),dtype=np.uint8)]).ravel()
    else:bits=np.unpackbits(octets)
    # Seeded random pre-roll gives both tone peaks for reference acquisition.
    # Pure 0101 at modulation index 1 can hide those peaks; no payload loss allowance.
    bits=np.r_[np.random.default_rng(17018).integers(0,2,12000,dtype=np.uint8),bits,np.tile([0,1],2400).astype(np.uint8)]
    bits=np.pad(bits,(0,(-len(bits))%48));bits.tofile(work/'bits.u8')
    soft=(1-2*bits.astype(np.float32));soft.tofile(work/'soft.f32')
    for noisy in [False,True]:
        channel=soft if not noisy else soft+rng.normal(0,0.45,len(soft)).astype(np.float32)
        channel.tofile(work/'soft.f32')
        run([work/'test','soft',profile,fs,work/'soft.f32',work/'soft-packets.bin'],env=env)
        run([work/('drs232_ldpc' if profile=='classic' else 'wenet_ldpc'),work/'soft.f32',work/'soft-ref.bin'],stderr=subprocess.DEVNULL)
        assert (work/'soft-packets.bin').read_bytes()==expected
        assert (work/'soft-ref.bin').read_bytes()==expected
    run([work/'reference','mod',fs,work/'bits.u8',work/'mod.cf32'])
    base=np.fromfile(work/'mod.cf32',dtype=np.complex64)
    # Remove positive-frequency translation used by the reference modem.
    base*=np.exp(-2j*np.pi*.25*np.arange(len(base)))
    if args.matrix_fixtures:
        base.tofile(work/(profile+'.cf32'))
        (work/(profile+'.expected')).write_bytes(expected)
        continue
    # Clean 2 rates, offset/noise, clock mismatch (includes reference Classic 115177), fades.
    for rate,cfo,snr_db,ppm,fade in [(2048000,0,100,0,False),(2000000,0,100,0,False),
            (2048000,35000,8,0,False),(2000000,-35000,8,0,False),
            (2000000,0,12,(-200 if profile=='classic' else 250),False),
            (2048000,20000,4,0,True),(2000000,0,-4,0,False)]:
        divisor=math.gcd(rate,fs);iq=resample_poly(base,rate//divisor,fs//divisor).astype(np.complex64)
        if ppm:
            # Positive ppm means transmitter symbol clock faster than nominal.
            src=np.arange(0,len(iq),1+ppm*1e-6);t=np.arange(len(iq))
            iq=(np.interp(src,t,iq.real)+1j*np.interp(src,t,iq.imag)).astype(np.complex64)
        n=np.arange(len(iq));iq*=np.exp(2j*np.pi*cfo*n/rate)
        if fade:
            gain=np.ones(len(iq));start=len(iq)//2;gain[start:start+rate//200]=0.02;iq*=gain
        # SNR is signal power / total complex white-noise power at SOURCE sample rate.
        sigma=math.sqrt(float(np.mean(abs(iq)**2))/10**(snr_db/10)/2)
        iq+=(rng.normal(0,sigma,len(iq))+1j*rng.normal(0,sigma,len(iq))).astype(np.complex64)
        iq.tofile(work/'iq.cf32')
        r=run([work/'test','iq',profile,rate,work/'iq.cf32',work/'packets.bin'],env=env,capture_output=True,text=True)
        stats=json.loads(r.stdout);actual=(work/'packets.bin').read_bytes()
        if snr_db==100:
            for encoding in ['cu8','cs16']:
                run([work/'pool-test',profile,rate,encoding,work/'iq.cf32',work/'pool-packets.bin'],env=env)
                assert (work/'pool-packets.bin').read_bytes()==expected
                run([work/'pool-test','auto-'+profile,rate,encoding,work/'iq.cf32',work/'auto-packets.bin'],env=env)
                assert (work/'auto-packets.bin').read_bytes()==expected
            result=run([work/'auto-cpu',rate,0 if profile=='classic' else 1,work/'iq.cf32'],env=env,capture_output=True,text=True)
            auto_cpu.append(json.loads(result.stdout));(work/'auto-cpu.json').write_text(json.dumps(auto_cpu,indent=2)+'\n')
        # Compare original upstream demod/deframer on IDENTICAL converted samples.
        run([work/'test','convert',profile,rate,work/'iq.cf32',work/'converted.cf32'],env=env)
        run([work/'reference','demod',fs,work/'converted.cf32',work/'ref-soft.f32'])
        run([work/('drs232_ldpc' if profile=='classic' else 'wenet_ldpc'),work/'ref-soft.f32',work/'ref-packets.bin'],stderr=subprocess.DEVNULL)
        ref=(work/'ref-packets.bin').read_bytes()
        assert all(actual[i:i+256] in payloads for i in range(0,len(actual),256))
        if not fade and snr_db>=8:assert actual==expected,(profile,rate,cfo,snr_db,ppm,stats,len(actual))
        if not fade and snr_db>=8:assert actual==ref,(profile,stats,len(ref))
        else:
            ref_packets=[ref[i:i+256] for i in range(0,len(ref),256)]
            assert actual==ref, (profile, stats, len(ref))
        row=dict(profile=profile,sourceRate=rate,offsetHz=cfo,snrDb=snr_db,ppm=ppm,fade=fade,expected=24,recovered=len(actual)//256,referenceRecovered=len(ref)//256,PER=1-len(actual)/len(expected),seed=17017,sha256=hashlib.sha256(iq.tobytes()).hexdigest(),stats=stats)
        results.append(row);print(json.dumps(row),flush=True)
if args.matrix_fixtures:
    print('Exported independent Wenet Classic/v2 vectors')
    raise SystemExit(0)
if not args.sanitize:run([work/'policy-test',work/'soft.f32'])
# Full image path fixture: three upstream-encoded images, one with a missing packet.
from PIL import Image
ssdv=work/'ssdv-oracle';ssdv.mkdir(exist_ok=True)
with tarfile.open(root/'tools/balloon/ssdv-upstream-d1ceda81.tar.gz') as archive:archive.extractall(ssdv,filter='data')
run(['gcc','-O2',ssdv/'main.c',ssdv/'ssdv.c',ssdv/'rs8.c','-o',work/'ssdv'])
image_payload=[]
for ident in [7,8,9]:
    card=Image.new('RGB',(160,112))
    card.putdata([((x*3+y*7+ident*20)%256,(x*11+y*2)%256,(x^y)*3%256) for y in range(112) for x in range(160)])
    card.save(work/'image-input.jpg',quality=85,subsampling=2)
    run([work/'ssdv','-e','-n','-c','ZARE','-i',ident,work/'image-input.jpg',work/'image.bin'],stderr=subprocess.DEVNULL)
    data=(work/'image.bin').read_bytes();packets=[data[i:i+256] for i in range(0,len(data),256)]
    assert len(packets)>3
    if ident==7:del packets[2]
    image_payload.extend(packets)
for name in ['ssdv','rs8']:
    run(['gcc',*flags,'-DZARE_SSDV_QUIET','-c',root/f'native/ssdv/vendor/{name}.c','-o',work/(name+'.o')])
run(['g++','-std=c++17',*flags,root/'tools/balloon/ssdv_stream_test.cpp',root/'native/balloon/ssdv_assembler.cpp',work/'ssdv.o',work/'rs8.o','-o',work/'image-test'])
for profile,fs,rate,encoding in [('classic',1152000,2048000,'cu8'),('v2',960000,2000000,'cs16')]:
    tx=Tx(profile=='v2');raw=b''.join(frame(tx,x,fec=True) for x in image_payload)
    octets=np.frombuffer(raw,dtype=np.uint8)
    bits=np.unpackbits(octets) if profile=='v2' else np.column_stack([np.zeros(len(octets),dtype=np.uint8),np.unpackbits(octets[:,None],axis=1)[:,::-1],np.ones(len(octets),dtype=np.uint8)]).ravel()
    bits=np.r_[np.random.default_rng(17018).integers(0,2,12000,dtype=np.uint8),bits,np.tile([0,1],2400).astype(np.uint8)]
    bits=np.pad(bits,(0,(-len(bits))%48));bits.tofile(work/'image-bits.u8')
    run([work/'reference','mod',fs,work/'image-bits.u8',work/'image-mod.cf32'])
    base=np.fromfile(work/'image-mod.cf32',dtype=np.complex64)*np.exp(-2j*np.pi*.25*np.arange(len(bits)*10))
    divisor=math.gcd(rate,fs);iq=resample_poly(base,rate//divisor,fs//divisor).astype(np.complex64);iq.tofile(work/'image-iq.cf32')
    run([work/'pool-test',profile,rate,encoding,work/'image-iq.cf32',work/'image-packets.bin'],env=env)
    assert (work/'image-packets.bin').read_bytes()==b''.join(image_payload)
    run([work/'pool-test','auto-'+profile,rate,encoding,work/'image-iq.cf32',work/'auto-image-packets.bin'],env=env)
    assert (work/'auto-image-packets.bin').read_bytes()==b''.join(image_payload)
    run([work/'image-test',work/'image-packets.bin',work],env=env)
    for file in work.glob('stream-*.jpg'):
        with Image.open(file) as image:image.load();assert image.size==(160,112)
(work/'results.json').write_text(json.dumps(results,indent=2)+'\n')
print('PASS Wenet reference modem/framing, arbitrary chunks, gaps, cancellation, duplicate EOF, bounded queue')
