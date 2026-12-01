#!/usr/bin/env python3
"""Build a manifest for private SigMF field files and independently generated RF scenes."""
import argparse,json,tarfile,subprocess
from pathlib import Path
import numpy as np
def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('out',type=Path)
    p.add_argument('--known',type=Path);p.add_argument('--unknown',type=Path)
    p.add_argument('--all-windows',action='store_true')
    a=p.parse_args();out=a.out.resolve();out.mkdir(parents=True,exist_ok=True)
    rows=[]
    def add(name,file,off,width,rate,center,target,bw,start,samples,**kw):
        rows.append(dict(name=name,file=str(file.resolve()),dataOffset=off,width=width,
            rate=rate,center=center,target=target,bandwidth=bw,start=start,samples=samples,**kw))
    field=list(a.known.glob('*.sigmf')) if a.known else []
    if a.unknown:field.append(a.unknown)
    for file in sorted(field):
        with tarfile.open(file,'r:') as archive:
            meta=next(m for m in archive if m.name.endswith('.sigmf-meta'))
            data=next(m for m in archive if m.name.endswith('.sigmf-data'))
            obj=json.load(archive.extractfile(meta));g=obj['global'];c=obj['captures'][0]
            rate=int(g['core:sample_rate']);center=int(c['core:frequency']);bw=int(c.get('zare:usable_bandwidth',rate))
            width={'cu8':2,'ci16_le':4,'cf32_le':8}[g['core:datatype']]
            selected=center+int(g.get('zare:receiver',{}).get('offsetHz',0))
            targets=[selected]
            if file.name.startswith('ais-'): targets=[161975000,162025000,162000000]
            for target in targets:
                starts=range(0,data.size//width,5*rate) if a.all_windows else [0]
                for start in starts:
                    add(file.stem+'@'+str(target)+'+'+str(start//rate),file,data.offset_data,width,rate,center,target,bw,start,
                        min(5*rate,data.size//width-start))
    rate=1024000;center=434550000;target=434475000
    rng=np.random.default_rng(41)
    for label in ('four','one','fading','offset','drift','noise','silence','cw','two-cw','am','fm','ook','adjacent','gap'):
        seconds=2 if label in ('noise','cw') else .5
        n=round(seconds*rate);t=np.arange(n)/rate
        gate=np.zeros(n);freq=np.zeros(n)
        for k in range(1 if label=='one' else 4):
            at=.031+k*.0957;sel=(t>=at)&(t<at+.04);bits=rng.choice([-1,1],300)
            gate[sel]=1;freq[sel]=bits[np.floor((t[sel]-at)*6100).astype(int)]*3000
        carrier=(target-center)+(1250 if label=='offset' else 0)+(t*2600 if label=='drift' else 0)
        ang=2*np.pi*np.cumsum(np.broadcast_to(carrier,(n,))+freq)/rate
        signal=.22*gate*np.exp(1j*ang)
        if label=='fading':signal*=.75+.2*np.cos(2*np.pi*21*t)
        ref=np.exp(2j*np.pi*(target-center)*t)
        if label in ('noise','silence'):signal=np.zeros(n,dtype=complex)
        if label=='cw':signal=.22*ref
        if label=='two-cw':signal=.14*ref*(np.exp(2j*np.pi*3000*t)+np.exp(-2j*np.pi*3000*t))
        audio=np.sin(2*np.pi*(410*t+24*t*t))*.6+np.sin(2*np.pi*1380*t)*.28
        if label=='am':signal=.16*ref*(1+.95*audio)
        if label=='fm':signal=.22*ref*np.exp(2j*np.pi*np.cumsum(audio*2700)/rate)
        if label=='ook':signal=.22*ref*gate
        if label=='adjacent':signal*=np.exp(2j*np.pi*68000*t)
        if label!='silence':signal+=.005*(rng.standard_normal(n)+1j*rng.standard_normal(n))
        path=out/(label+'.cf32');signal.astype('<c8').tofile(path)
        add(label,path,0,8,rate,center,target,rate,0,n,**({'gapAt':n//2} if label=='gap' else {}))
    # Text-to-speech is generated locally. No human voice is stored in the handoff.
    from scipy.signal import resample_poly
    audio=subprocess.check_output(['ffmpeg','-hide_banner','-loglevel','error','-f','lavfi','-i',
        "flite=text=the receiver is tuned to a quiet channel on the coast:voice=kal",'-ar','16000','-f','s16le','-'])
    speech=np.frombuffer(audio,'<i2').astype(float)/32768
    x=resample_poly(speech,64,1)
    phase=2*np.pi*(target-center)*np.arange(len(x))/rate
    for label,signal in [('am-speech',.28*(1+.75*x/np.max(abs(x)))*np.exp(1j*phase)),
                         ('fm-speech',.28*np.exp(1j*(phase+2*np.pi*np.cumsum(3300*x/np.max(abs(x)))/rate)))]:
        path=out/(label+'.cf32');signal.astype('<c8').tofile(path)
        add(label,path,0,8,rate,center,target,rate,0,len(x))
    hint=out/'hint-cu8.iq';raw=np.tile(np.array([160,128],dtype='u1'),2048000*2);raw.tofile(hint)
    add('carrier-on-1090',hint,0,2,2048000,1090000000,1090000000,2048000,0,2048000*2)
    extra=next((r for r in rows if r['name'].startswith('ism-rsp1b@')),None)
    if extra and a.all_windows:
        rows.append(dict(extra,name='ism-overlap43',start=43*extra['rate'],samples=5*extra['rate']))
    (out/'manifest.json').write_text(json.dumps(rows,indent=2))
if __name__=='__main__':main()
