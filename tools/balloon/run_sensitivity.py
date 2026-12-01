#!/usr/bin/env python3
"""Paired source-SNR sweep; refine crossings; CPU pinned single-core release timing."""
import sys, platform, time
from pathlib import Path
setup=Path(__file__).with_name('run_wenet_tests.py').read_text().split('results=[]')[0]
exec(compile(setup,str(Path(__file__).with_name('run_wenet_tests.py')),'exec'))
assert not args.sanitize, 'Run sensitivity/CPU with release flags'
core=min(os.sched_getaffinity(0));os.sched_setaffinity(0,{core})
report={'definition':'signal / total complex noise at source sample rate; PER counts missing known payloads',
        'host':platform.platform(),'processor':Path('/proc/cpuinfo').read_text().split('model name')[1].split('\n')[0],
        'affinity':[core],'flags':flags,'compiler':subprocess.check_output(['g++','--version'],text=True).splitlines()[0],
        'referenceConversion':'scipy.signal.resample_poly, default Kaiser beta=5, followed by +Fs/4 shift; same source-rate noisy IQ',
        'sensitivity':[],'cpu':[]}
seeds=[17031,17032,17033]; count=64
for profile,fs in [('classic',1152000),('v2',960000)]:
    rng=np.random.default_rng(17030)
    payloads=[i.to_bytes(2,'little')+rng.integers(0,256,254,dtype=np.uint8).tobytes() for i in range(count)]
    tx=Tx(profile=='v2'); octets=np.frombuffer(b''.join(frame(tx,x,fec=True) for x in payloads),dtype=np.uint8)
    bits=np.unpackbits(octets) if profile=='v2' else np.column_stack([np.zeros(len(octets),dtype=np.uint8),np.unpackbits(octets[:,None],axis=1)[:,::-1],np.ones(len(octets),dtype=np.uint8)]).ravel()
    bits=np.r_[np.random.default_rng(17018).integers(0,2,12000,dtype=np.uint8),bits,np.tile([0,1],2400).astype(np.uint8)]
    bits=np.pad(bits,(0,(-len(bits))%48));bits.tofile(work/'bits.u8')
    run([work/'reference','mod',fs,work/'bits.u8',work/'mod.cf32'])
    base=np.fromfile(work/'mod.cf32',dtype=np.complex64)*np.exp(-2j*np.pi*.25*np.arange(len(bits)*10))
    for rate in [2048000,2000000]:
        d=math.gcd(rate,fs); clean=resample_poly(base,rate//d,fs//d).astype(np.complex64)
        rows={}
        def measure(snr):
            totals=[0,0];details=[]
            for seed in seeds:
                rng=np.random.default_rng(seed); sigma=math.sqrt(float(np.mean(abs(clean)**2))/10**(snr/10)/2)
                iq=clean+(rng.normal(0,sigma,len(clean))+1j*rng.normal(0,sigma,len(clean))).astype(np.complex64)
                iq.tofile(work/'iq.cf32')
                run([work/'test','iq',profile,rate,work/'iq.cf32',work/'packets.bin'],stdout=subprocess.DEVNULL)
                # Independent oracle conversion: scipy's default Kaiser polyphase FIR.
                reference_iq=resample_poly(iq,fs//d,rate//d).astype(np.complex64)
                reference_iq*=np.exp(2j*np.pi*.25*np.arange(len(reference_iq)))
                reference_iq.tofile(work/'converted.cf32')
                run([work/'reference','demod',fs,work/'converted.cf32',work/'ref-soft.f32'])
                run([work/('drs232_ldpc' if profile=='classic' else 'wenet_ldpc'),work/'ref-soft.f32',work/'ref.bin'],stderr=subprocess.DEVNULL)
                a=(work/'packets.bin').read_bytes();b=(work/'ref.bin').read_bytes()
                for data in [a,b]:
                    assert len(data)%256==0
                    packets=[data[i:i+256] for i in range(0,len(data),256)]
                    assert len(set(packets))==len(packets) and all(x in payloads for x in packets)
                totals[0]+=len(a)//256;totals[1]+=len(b)//256
                details.append({'seed':seed,'recovered':len(a)//256,'referenceRecovered':len(b)//256,'identical':a==b,'iqSha256':hashlib.sha256(iq.tobytes()).hexdigest()})
            row={'snrDb':snr,'packets':count*len(seeds),'recovered':totals[0],'referenceRecovered':totals[1], 'PER':1-totals[0]/(count*len(seeds)),'referencePER':1-totals[1]/(count*len(seeds)), 'seeds':details}
            for key, recovered in [('perInterval95',totals[0]),('referencePerInterval95',totals[1])]:
                n=count*len(seeds);fail=(n-recovered)/n;z=1.959963984540054;den=1+z*z/n
                mid=(fail+z*z/(2*n))/den;half=z*math.sqrt(fail*(1-fail)/n+z*z/(4*n*n))/den
                row[key]=[max(0,mid-half),min(1,mid+half)]
            rows[snr]=row;print(json.dumps(row),flush=True)
            return row
        for snr in range(-4,9):measure(snr)
        def bracket(key):
            points=sorted(rows)
            exact=[x for x in points if rows[x][key]==.5]
            if exact:return (exact[0],exact[0])
            crossings=[(a,b) for a,b in zip(points,points[1:]) if rows[a][key]>=.5 and rows[b][key]<=.5]
            assert len(crossings)==1,(profile,rate,key,crossings)
            return crossings[0]
        spans=set([bracket('PER'),bracket('referencePER')])
        for a,b in spans:
            for snr in np.arange(a+.25,b,.25):
                if float(snr) not in rows:measure(float(snr))
        def crossing(key):
            a,b=bracket(key)
            if a==b:return a
            x=rows[a][key];y=rows[b][key]
            return a+(x-.5)*(b-a)/(x-y)
        z=crossing('PER');r=crossing('referencePER')
        entry={'profile':profile,'sourceRate':rate,'points':[rows[k] for k in sorted(rows)],'thresholdDb':z,'referenceThresholdDb':r,'differenceDb':z-r,'pass':abs(z-r)<=.5,
               'uncertainty':'0.25 dB bracketing; 192 packets per point over 3 paired noise seeds. Finite-sample estimate, not RF qualification.'}
        report['sensitivity'].append(entry)
        clean.tofile(work/'iq.cf32')
        for repeat in range(4):
            result=run([work/'test','bench',profile,rate,work/'iq.cf32',work/'unused.bin'],capture_output=True,text=True)
            if repeat:report['cpu'].append(dict(profile=profile,sourceRate=rate,repeat=repeat,**json.loads(result.stdout)))
        (work/'results.json').write_text(json.dumps(report,indent=2)+'\n')
        assert entry['pass'],entry
print(json.dumps(report['cpu'],indent=2),flush=True)
print('PASS paired sensitivity threshold difference <= 0.5 dB',flush=True)
