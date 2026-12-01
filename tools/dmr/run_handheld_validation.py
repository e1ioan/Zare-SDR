#!/usr/bin/env python3
"""TEST ONLY. Generated single-MS/direct bursts + reburst known AMBE + CU8.
Run run_validation.py --download first in the same EXTERNAL --work directory.
No APKs. No claim of captured RF, human listening, or physical-phone acceptance.
"""
import argparse, csv, hashlib, json, os, subprocess
from pathlib import Path
import numpy as np
ROOT=Path(__file__).resolve().parents[2]
TOOLS=ROOT/'tools/dmr'
def run(cmd,**kw):return subprocess.run([str(x) for x in cmd],check=True,**kw)
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def modulate(src,dest,rate,offset):
    # Nominal DMR levels: +/-648/1944 Hz, zero in synthetic RF-off windows.
    # Rectangular symbol test waveform, not a full RF transmitter model.
    d=np.fromfile(src,dtype='<i2').astype(float)
    phase=np.r_[0.,np.cumsum(d*(648/6000)*(2*np.pi/48000))]
    count=len(d)*rate//48000
    with dest.open('wb') as out:
        for first in range(0,count,65536):
            i=np.arange(first,min(first+65536,count),dtype=float)
            t=i*48000/rate;left=t.astype(np.int64);fraction=t-left
            p=phase[left]+(phase[left+1]-phase[left])*fraction+2*np.pi*offset*i/rate
            z=np.empty((len(i),2),dtype=np.uint8)
            z[:,0]=np.rint(127.5+100*np.cos(p));z[:,1]=np.rint(127.5+100*np.sin(p));out.write(z.tobytes())
    return count

def main():
    ap=argparse.ArgumentParser(description=__doc__);ap.add_argument('--work',required=True,type=Path);ap.add_argument('--cmake',default='cmake');ap.add_argument('--java',default='java');a=ap.parse_args()
    w=a.work.resolve()
    if w.is_relative_to(ROOT):raise SystemExit('Work directory must be outside source')
    m=w/'mmdvm_oracle';truth=w/'chunk1.ambe.csv'
    if not truth.exists():raise SystemExit('First run run_validation.py --download with this --work')
    b=w/'handheld-build';run([a.cmake,'-S',TOOLS,'-B',b,'-DCMAKE_BUILD_TYPE=Release']);run([a.cmake,'--build',b,'-j2'])
    names=['DMREmbeddedData','DMRLC','DMREMB','QR1676','Hamming','CRC','Utils','DMRSlotType','Golay2087']
    generator=w/'generate-handheld';run(['g++','-std=c++17','-O2','-ffunction-sections','-fdata-sections','-Wl,--gc-sections','-I'+str(m),'-I'+str(w/'include'),TOOLS/'generate_protocol_fixture.cpp',*[m/(n+'.cpp') for n in names],'-o',generator])
    cases=[];modes=['handheld-ms','handheld-direct-slot1','handheld-direct-slot2']
    for mode in modes+['handheld-ms-slot2']:
        for suffix in ['', '-protected','-pi-only','-so-only','-unknown','-corrupt']:
            name=mode+suffix;f=w/(name+'.dis');run([generator,f,name])
            for bypass in ([False,True] if suffix else [False]):
                prefix=w/(name+('-bypass' if bypass else ''))
                r=run([b/'dmr_handheld_test',f,name,'-',prefix]+(['--ignore-privacy'] if bypass else []),capture_output=True,text=True)
                print(r.stdout,end='');cases.append(dict(mode=name,bypass=bypass,sha256=sha(f),result=r.stdout.strip()))
    for mode in modes:
        r=run([b/'dmr_handheld_test',w/(mode+'.dis'),mode,'-',w/(mode+'-late'),'--late'],capture_output=True,text=True)
        print(r.stdout,end='');cases.append(dict(mode=mode,lateEntry=True,result=r.stdout.strip()))
    r=run([b/'dmr_handheld_transition_test',*[w/(m+'.dis') for m in modes]],capture_output=True,text=True);print(r.stdout,end='');transition=r.stdout.strip()
    speech=[]
    truthRows=list(csv.reader(truth.open()))
    for mode in modes:
        f=w/('voice-'+mode+'.dis');run([generator,f,mode,truth]);prefix=w/('voice-'+mode)
        r=run([b/'dmr_handheld_test',f,mode,truth,prefix],capture_output=True,text=True);print(r.stdout,end='')
        oracle=run([a.java,'-cp',str(w/'jars/*')+os.pathsep+str(w/'classes'),'VocoderOracle',str(prefix)+'.ambe.csv',str(prefix)+'-jmbe.s16'],capture_output=True,text=True)
        print(oracle.stdout,end='');iq=[]
        for rate,offset in [(1024000,100000),(2048000,-100000)]:
            file=w/(mode+f'-{rate}.cu8');count=modulate(f,file,rate,offset);hashes=[];reports=[]
            for chunk in [16384,4096]:
                pre=w/(mode+f'-{rate}-{chunk}');result=run([b/'dmr_iq_probe',file,rate,offset,pre,chunk],capture_output=True,text=True)
                report=json.loads(result.stdout);reports.append(report);rows=list(csv.reader(Path(str(pre)+'.csv').open()));hashes.append(sha(Path(str(pre)+'.csv')))
                assert count==report['complexSamples'] and report['outputDrops']==0
                assert len(rows)==(431 if mode.endswith('slot2') else 432)
                assert len({row[6] for row in rows})==1
                assert [int(row[7]) for row in rows]==list(range(0,len(rows)*160,160))
                rawExact=sum(row[8]==expected[0] for row,expected in zip(rows,truthRows))
                paramExact=sum(row[9:18]==expected[1:10] for row,expected in zip(rows,truthRows))
                assert rawExact>=410 and paramExact>=415
                report.update(encodedTruthExact=rawExact,parameterTruthExact=paramExact)
                for row in rows:
                    assert row[:4]==[str(2 if mode.endswith('slot2') else 1),'234002','92','4']
                    assert row[20:23]==(['1','0','0'] if mode=='handheld-ms' else ['2','1','0'])
                    assert 0<=int(row[4])<count and int(row[5]) in [0,1,2]
                independent=w/'handheld-iq.ambe.csv'
                with independent.open('w') as out:csv.writer(out).writerows(row[8:19] for row in rows)
                run([a.java,'-cp',str(w/'jars/*')+os.pathsep+str(w/'classes'),'VocoderOracle',independent,w/'handheld-iq-jmbe.s16'])
            assert hashes[0]==hashes[1],'Fragmentation changed speech/metadata/clocks'
            iq.append(dict(rate=rate,offset=offset,sha256=sha(file),runs=reports,csvSha256=hashes[0]))
        speech.append(dict(mode=mode,sha256=sha(f),discriminator=r.stdout.strip(),oracle=oracle.stdout.strip(),iq=iq))
    r=run([b/'dmr_handheld_transition_test','--iq',*[w/(mode+'-1024000.cu8') for mode in modes]],capture_output=True,text=True)
    print(r.stdout,end='');iqTransition=r.stdout.strip()
    report=dict(iqTransition=iqTransition,scope='Generated/remodulated host evidence only. Phone, captured RF and human listening acceptance pending.',protocol=cases,transition=transition,speech=speech,limitations='Both discriminator and production CU8 paths emit all available frames with continuous codec indices after strict direct-sync acquisition; some payload bits/parameters still differ from truth. See measured truthExact/truthChanged counts; passing qualification bounds is not an error-free receiver claim.')
    (w/'HANDHELD_RESULT.json').write_text(json.dumps(report,indent=2)+'\n')
if __name__=='__main__':main()
