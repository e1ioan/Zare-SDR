#!/usr/bin/env python3
"""Headless IQ + independent synthetic protocol qualification, never builds APKs.
All recordings, derived IQ, oracle source/binaries and outputs stay outside ROOT.
Requires base run_validation prerequisites plus requirements-iq-test.txt.
"""
from pathlib import Path
import argparse, csv, hashlib, json, os, subprocess, sys
ROOT=Path(__file__).resolve().parents[2]
TOOLS=ROOT/'tools/dmr'
def run(command,**kwargs):
    return subprocess.run(list(map(str,command)),check=True,**kwargs)
def sha(path):
    value=hashlib.sha256()
    with path.open('rb') as f:
        for data in iter(lambda:f.read(1048576),b''):value.update(data)
    return value.hexdigest()
def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--work',required=True,type=Path);ap.add_argument('--download',action='store_true')
    ap.add_argument('--cmake',default='cmake');ap.add_argument('--java',default='java');ap.add_argument('--javac',default='javac')
    args=ap.parse_args();work=args.work.resolve()
    if work.is_relative_to(ROOT):raise SystemExit('Output must be outside source')
    work.mkdir(parents=True,exist_ok=True)
    cmd=[sys.executable,TOOLS/'run_validation.py','--work',work,'--cmake',args.cmake,'--java',args.java,'--javac',args.javac]
    if args.download:cmd+=['--download']
    run(cmd)
    build=work/'build';mmdvm=work/'mmdvm_oracle'
    run([build/'dmr_iq_test'])
    upstream=['DMREmbeddedData','DMRLC','DMREMB','QR1676','Hamming','CRC','Utils','DMRSlotType','Golay2087']
    run(['g++','-std=c++17','-O2','-ffunction-sections','-fdata-sections','-Wl,--gc-sections',f'-I{mmdvm}',f'-I{work}/include',
         TOOLS/'generate_protocol_fixture.cpp',*[mmdvm/(name+'.cpp') for name in upstream],'-o',work/'generate-protocol'])
    protocol=[]
    for mode in ['dual','private','protected','pi-only','so-only','unknown','corrupt','transition']:
        file=work/(mode+'.dis');run([work/'generate-protocol',file,mode])
        result=run([build/'dmr_protocol_test',file,mode],capture_output=True,text=True)
        print(result.stdout,end='');protocol.append({'mode':mode,'sha256':sha(file),'result':result.stdout.strip()})
    late=run([build/'dmr_protocol_test',work/'dual.dis','dual',50000],capture_output=True,text=True)
    print('late entry: '+late.stdout,end='')
    reference={row[0] for row in csv.reader((work/'chunk1.ambe.csv').read_text().splitlines())}
    iqResults=[]
    for rate,offset in [(1024000,100000),(2048000,-100000)]:
        file=work/f'synthetic-{rate}.cu8'
        generated=run([sys.executable,TOOLS/'modulate_fixture.py',work/'dmr_it_8.dis',file,'--rate',rate,'--offset',offset],capture_output=True,text=True)
        generation=json.loads(generated.stdout);reports=[]
        for chunk in [16384,4096]:
            prefix=work/f'iq-{rate}-{chunk}'
            result=run([build/'dmr_iq_probe',file,rate,offset,prefix,chunk],capture_output=True,text=True)
            report=json.loads(result.stdout);reports.append(report)
            assert report['complexSamples']==generation['complexSamples'] and report['outputDrops']==0
        a=work/f'iq-{rate}-16384.csv';b=work/f'iq-{rate}-4096.csv'
        assert sha(a)==sha(b),'Block size changed audio/metadata/source clocks'
        rows=list(csv.reader(a.read_text().splitlines()))
        assert len(rows)>=600 and reports[0]['slot1']==0 and reports[0]['slot2']==len(rows)
        overlap=0;previousCall=-1;previousPcm=0
        for row in rows:
            assert row[:4]==['2','2222223','19535','4']
            assert 0<=int(row[4])<generation['complexSamples'] and 0<=int(row[5])<3
            call,pcm=int(row[6]),int(row[7]);assert pcm%160==0
            if call==previousCall:assert pcm>=previousPcm+160
            previousCall,previousPcm=call,pcm
            overlap+=row[8] in reference
        assert overlap>=500,'Too few encoded frames agree with independent discriminator path'
        oracle=work/f'iq-{rate}.ambe.csv'
        with oracle.open('w') as f:
            writer=csv.writer(f);writer.writerows(row[8:19] for row in rows)
        result=run([args.java,'-cp',str(work/'jars/*')+os.pathsep+str(work/'classes'),'VocoderOracle',oracle,work/f'iq-{rate}-jmbe.s16'],capture_output=True,text=True)
        print(result.stdout,end='')
        run([build/'dmr_iq_test',file,rate,offset])
        iqResults.append({'generator':generation,'runs':reports,'encodedReferenceOverlap':overlap,
                          'metadataAudioClockCsvSha256':sha(a),'independentParameterOracle':result.stdout.strip()})
    report={'stage':'headless IQ/frontend and protocol qualification only; not live Android integration',
            'protocolFixtures':protocol,'lateEntry':late.stdout.strip(),'iq':iqResults,
            'clockValidation':'known FM phase waveform, rational thirds, both rates, +/-100kHz and block invariance passed',
            'sourceBoundaries':'gaps, stale tickets/drains, EOF, restart, cancel, bounded mailbox and source replacement passed',
            'qualificationLimits':'synthetic protocol/silence and remodulated recording, not captured IQ/RF, phone or human listening',
            'outputUse':'source positions are delay-corrected discriminator observations, not RF voice-frame start times'}
    (work/'IQ_RESULT.json').write_text(json.dumps(report,indent=2)+'\n')
    print(json.dumps(report,indent=2))
    run([sys.executable,TOOLS/'run_aux_validation.py','--work',work,'--cmake',args.cmake])
if __name__=='__main__':main()
