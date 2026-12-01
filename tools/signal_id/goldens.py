#!/usr/bin/env python3
"""Wrap independently attributed decoder fixtures as IQ and create discriminating control windows."""
import argparse, hashlib, importlib.util, json, re, subprocess, sys
from pathlib import Path
import numpy as np
from scipy.io import wavfile
from scipy.signal import resample_poly
from math import gcd
ROOT=Path(__file__).resolve().parents[2];RES=ROOT/'core/src/test/resources/decoders'
def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('out',type=Path)
    p.add_argument('--m17',type=Path,required=True,help='independent libm17 vectors from tools/m17/run.sh')
    p.add_argument('--mmdvm',type=Path,required=True,help='MMDVMHost pinned by tools/dmr/PINNED.json')
    a=p.parse_args();out=a.out.resolve();out.mkdir(parents=True,exist_ok=True);m=a.mmdvm.resolve()
    commit=json.loads((ROOT/'tools/dmr/PINNED.json').read_text())['mmdvm_oracle']['commit']
    assert subprocess.check_output(['git','-C',m,'rev-parse','HEAD'],text=True).strip()==commit
    rate=1024000;rows=[]
    def add(name,path,width,center,target,start=0,rs=rate):
        total=path.stat().st_size//width
        rows.append(dict(name=name,file=str(path.resolve()),dataOffset=0,width=width,rate=rs,center=center,
            target=target,bandwidth=rs,start=round(start*rs),samples=min(total-round(start*rs),5*rs)))
    def rf(name,z,c,t):
        dest=out/(name+'.cu8');iq=np.column_stack((z.real,z.imag))
        np.clip(np.rint(iq*127.5+127.5),0,255).astype('u1').tofile(dest);add(name,dest,2,c,t)
    def wav(name,path,center,kind,delta=0):
        sr,x=wavfile.read(path);x=(x[:,0] if x.ndim==2 else x).astype(float)/32768.;g=gcd(sr,rate)
        x=resample_poly(x,rate//g,sr//g);phase=np.arange(len(x))*2*np.pi*delta/rate
        if kind=='am':z=.37*(1+.82*x/max(abs(x)))*np.exp(1j*phase)
        else:z=.5*np.exp(1j*(phase+2*np.pi*np.cumsum(x)*75000/rate))
        rf(name,z,center,center+delta)
    wav('acars-acarsdec',RES/'acars/acarsdec-test.wav',131525000,'am',80000)
    path=out/'acars-acarsdec.cu8'
    for n in range(5,int(path.stat().st_size/2/rate),5):add('acars+'+str(n),path,2,131525000,131605000,n)
    wav('rds-pifmrds',RES/'rds/pifmrds_256000_clean.wav',98100000,'wfm',-35000)
    add('rs41',RES/'rs41/clean-1024000.cu8',2,402500000,402500000)
    add('rs41-impaired',RES/'rs41/impaired-1024000.cu8',2,402500000,402500000)
    raw=np.fromfile(RES/'rs41/clean-1024000.cu8',dtype='u1').reshape(-1,2).astype(np.float32)/127.5-1
    shifted=(raw[:,0]+1j*raw[:,1])*np.exp(2j*np.pi*62500*np.arange(len(raw))/rate)
    rf('rs41-offcenter',shifted,402437500,402500000)
    add('rs41-adjacent',out/'rs41-offcenter.cu8',2,402437500,402440000)
    spec=importlib.util.spec_from_file_location('m17rf',ROOT/'tools/m17/rf.py')
    m17=importlib.util.module_from_spec(spec);spec.loader.exec_module(m17)
    hashes=json.loads((ROOT/'tools/m17/golden-sha256.json').read_text())
    for name in ('3200','late','badlsf'):
        sym=a.m17/(name+'.sym');assert hashlib.sha256(sym.read_bytes()).hexdigest()==hashes[sym.name]
        z=m17.iq(np.fromfile(sym,dtype='i1'),rate,offset=40000,snr=26)
        rf('m17-'+name,z,433400000,433440000)
        if name=='3200':
            add('m17-adjacent',out/('m17-'+name+'.cu8'),2,433400000,433490000)
            t=np.arange(len(z))/rate;gate=(t%.0957)<.040
            rng=np.random.default_rng(9027);bits=rng.choice([-1,1],int(t[-1]*6100)+2)
            wanted=.07*gate*np.exp(2j*np.pi*np.cumsum(90000+3000*bits[(t*6100).astype(int)])/rate)
            rf('m17-beside-fsk',z+wanted,433400000,433490000)
    # Compile the pinned transmitter's own BCH encoder. Take its sync, idle and
    # batch length from its public declarations, independently of the matcher.
    src=(m/'POCSAGControl.cpp').read_text()
    method=src[src.index('void CPOCSAGControl::addBCHAndParity'):src.index('void CPOCSAGControl::writeQueue')]
    method=method.replace('CPOCSAGControl::','').replace(') const',')')
    enc=out/'pocsag_oracle.cpp';enc.write_text('#include <cstdint>\n#include <cstdio>\n'+method+
        'int main(){ for(unsigned int n=0;n<64;++n){uint32_t w=((0x100000u+n*323u)&0x1fffffu)<<11; addBCHAndParity(w); printf("%08x\\n",w);} }\n')
    exe=out/'pocsag_oracle';subprocess.run(['c++',str(enc),'-o',str(exe)],check=True)
    words=[int(s,16) for s in subprocess.check_output([exe],text=True).split()]
    constants=(m/'POCSAGDefines.h').read_text()
    sync=int(re.search(r'POCSAG_SYNC_WORD\s*=\s*(0x[0-9A-F]+)',constants).group(1),16)
    length=int(re.search(r'POCSAG_FRAME_LENGTH_WORDS\s*=\s*(\d+)',constants).group(1))
    for baud in (512,1200,2400):
        for case in (('normal','inverted','isolated','wrong-spacing','bad-followup','wrong-rate') if baud==1200 else ('normal',)):
            words_per=length-1+(1 if case=='wrong-spacing' else 0)
            batches=[]
            for j in range(1 if case=='isolated' else 3):
                text=[sync]+words[j*4:j*4+words_per]
                if case=='bad-followup':text[1]^=8
                batches.extend(text)
            bits=np.array([int(ch) for w in batches for ch in f'{w:032b}'])
            bits=np.r_[np.arange(105)%2,bits,np.zeros(20,dtype=int)]
            clock=baud*(1.06 if case=='wrong-rate' else 1)
            t=np.arange(int(len(bits)*rate/clock))/rate
            f=np.where(bits[np.minimum((t*clock).astype(int),len(bits)-1)]==1,-4500.,4500.)
            z=.28*np.exp(2j*np.pi*np.cumsum(((-f if case=='inverted' else f)+750-50000))/rate)
            rng=np.random.default_rng(101); z+=.008*(rng.standard_normal(len(z))+1j*rng.standard_normal(len(z)))
            rf('pocsag-'+str(baud)+'-'+case,z,153500000,153450000)
    # Clear full-LC vector from the independent MMDVM encoder, no speech input.
    inc=out/'include';inc.mkdir(exist_ok=True)
    if not (inc/'nlohmann').exists():
        for candidate in (m/'include/nlohmann',m.parent/'include/nlohmann',Path('/usr/include/nlohmann')):
            if candidate.is_dir():(inc/'nlohmann').symlink_to(candidate.resolve());break
    generator=out/'generate-dmr'
    names=['DMREmbeddedData','DMRLC','DMREMB','QR1676','Hamming','CRC','Utils','DMRSlotType','Golay2087','BPTC19696','RS129']
    subprocess.run(['c++','-std=c++17','-O2','-ffunction-sections','-fdata-sections','-Wl,--gc-sections','-I'+str(m),'-I'+str(inc),
        str(ROOT/'tools/dmr/generate_protocol_fixture.cpp'),*[str(m/(n+'.cpp')) for n in names],'-o',str(generator)],check=True)
    for variant in ('private','protected'):
        dis=out/(variant+'.dis');subprocess.run([generator,dis,variant],check=True)
        d=np.fromfile(dis,'<i2')[:48000*3]/18000*1944;t=np.arange(int(len(d)*rate/48000))/rate
        freq=np.interp(t*48000,np.arange(len(d)),d)
        rf('dmr-'+variant,.37*np.exp(2j*np.pi*np.cumsum(freq+35000)/rate),438400000,438435000)
    oracle=out/'dmr-burst-oracle'
    subprocess.run(['c++','-std=c++17','-O2','-ffunction-sections','-fdata-sections','-Wl,--gc-sections','-I'+str(m),'-I'+str(inc),
        str(Path(__file__).with_name('dmr_oracle.cpp')),*[str(m/(n+'.cpp')) for n in names],'-o',str(oracle)],check=True)
    for kind,label in [(1,'lc'),(2,'terminator'),(3,'csbk'),(6,'header')]:
        for bad in ([0,1] if kind==3 else [0]):
            air=np.frombuffer(subprocess.check_output([oracle,str(kind),str(bad)]),dtype='u1')
            bits=np.unpackbits(air);dibits=bits[::2]*2+bits[1::2]
            alphabet=np.array([648.,1944.,-648.,-1944.])
            hz=np.tile(np.r_[np.zeros(12),alphabet[dibits]],12)
            t=np.arange(int(len(hz)*rate/4800))/rate
            z=.4*np.exp(2j*np.pi*np.cumsum(hz[np.floor(t*4800).astype(int)]+35000)/rate)
            rf('dmr-'+label+('-corrupt' if bad else ''),z,438400000,438435000)
    (out/'goldens.json').write_text(json.dumps(rows,indent=2))
if __name__=='__main__':main()
