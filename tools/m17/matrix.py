"""Compare the production discriminator, frame decoder and speech library with the independent TX."""
import argparse, ctypes as C, re, subprocess
from pathlib import Path
from rf import iq,wire
import numpy as np
p=argparse.ArgumentParser()
for arg in ('vectors','runner','speech','out'): p.add_argument(arg,type=Path)
a=p.parse_args()
a.out.mkdir(exist_ok=True,parents=True)
root=Path(__file__).resolve().parents[2]
rtl=(root/'core/src/main/kotlin/dev/carpathian/sdr/core/RtlCapabilities.kt').read_text().split('setOf(',1)[1].split(')',1)[0]
rsp=(root/'native/rsp/acquisition_modes.h').read_text()
pairs=[(int(n.replace('_','')),'cu8') for n in re.findall(r'[0-9_]+',rtl)]
pairs += [(int(x.replace("'","")),'cs16') for x in re.findall(r"\{([0-9']+), sdrplay_api_BW",rsp)]
assert {r for r,_ in pairs}==set(map(int,re.findall(r'SDR_INPUT_RATE\((\d+)',(root/'native/common/input_rates.def').read_text())))
speech=C.CDLL(str(a.speech.resolve()))
speech.m17_speech_open.restype=C.c_void_p
speech.m17_speech_decode.argtypes=[C.c_void_p,C.c_char_p,C.c_void_p]
speech.m17_speech_close.argtypes=[C.c_void_p]
def run(name,rate,fmt,offset=0,cfo=0,snr=None,noise=False):
    s=np.fromfile(a.vectors/(name+'.sym'),np.int8)
    data=wire(iq(s,rate,offset,cfo,snr,noise_only=noise),fmt)
    r=subprocess.run([a.runner,str(rate),str(offset),fmt],input=data,stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=True)
    key='-'.join(map(str,(name,rate,fmt,offset,cfo,snr,noise)))
    (a.out/(key+'.frames')).write_bytes(r.stdout)
    return [(int(k),int(g),bytes.fromhex(b)) for k,g,at,f,b in (l.split() for l in r.stdout.decode().splitlines())],key,r.stderr.decode().strip()
def verify(name,rows):
    assert rows[0][0:2]==(1,1) and rows[-1][0]==4, (name,rows)
    if name=='sms':
        app=(a.vectors/'sms.application').read_bytes()
        data=b''.join(b[:(b[25]>>2)&31] if b[25]&128 else b[:25] for k,g,b in rows if k==3 and g)
        assert data[:-2]==app
        return '2/2 packet frames'
    if name!='opendmr': assert rows[0][2]==(a.vectors/(name+'.lsf')).read_bytes()
    hi=name!='1600'
    ref=(a.vectors/(name+'.bits')).read_bytes()
    obs=b''; pcm=b''
    handle=speech.m17_speech_open(hi)
    assert handle
    try:
        for i,(k,good,b) in enumerate(rows[1:-1]):
            assert k==2 and good and int.from_bytes(b[:2],'big')==(i | (32768 if i==11 else 0))
            bits=b[2:18 if hi else 10]
            if not hi: assert b[10:18]==bytes(range(8*i,8*i+8))
            obs+=bits
            out=(C.c_int16*320)()
            speech.m17_speech_decode(handle,bits,out)
            pcm+=bytes(out)
    finally: speech.m17_speech_close(handle)
    assert ref==obs,(name,'payload mismatch')
    expected=(a.vectors/(name+'.pcm')).read_bytes()
    assert pcm==expected,(name,'PCM mismatch',sum(x!=y for x,y in zip(pcm,expected)))
    return '12/12 stream frames, 3840/3840 PCM samples'
# SigMF admits every supported encoding independently of the hardware mode that recorded it.
replay_pairs = [(r, f) for r in sorted({r for r, _ in pairs})
                for f in ('cu8', 'cs16', 'cf32') if (r, f) not in pairs]
print(f'{len(pairs)} hardware pairs, {len(replay_pairs)} additional IQ replay pairs', flush=True)
for rate,fmt in pairs + replay_pairs:
    for name in ('3200','1600','sms'):
        rows,key,timing=run(name,rate,fmt)
        print(key,verify(name,rows),timing,flush=True)
for name,rate,fmt,off,cfo,snr in [
    ('opendmr',250000,'cu8',0,0,None),
    ('opendmr',2048000,'cs16',-90000,-650,12),
    ('3200',250000,'cu8',119000,450,18),
    ('1600',250000,'cu8',-119000,-450,12),
    ('sms',1024000,'cu8',85000,-600,8)]:
    rows,key,timing=run(name,rate,fmt,off,cfo,snr)
    print(key,verify(name,rows),timing,flush=True)
for name in ('golay3','golay4','encryptedmixed','noidentity','metaupdate','zero','range','badlsf','badpacket','late','missing','conflict','maximum','nofix','order','truncated','typed','privacy','signed'):
    run(name,250000,'cu8')
rows,_,_=run('3200',250000,'cu8',snr=8,noise=True)
print('Noise only, candidate frames',len(rows))
