#!/usr/bin/env python3
"""Source-only clear DMR data milestone validation. No APKs or device access.
--work must be outside source; --mmdvm is the checksum-pinned test checkout.
Requires Python3+NumPy, CMake>=3.22, g++, and MMDVM's nlohmann include directory.
"""
import argparse,hashlib,json,subprocess,sys
from pathlib import Path
from generate_data_vectors import generate
from run_handheld_validation import modulate
ROOT=Path(__file__).resolve().parents[2]

def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--work',type=Path,required=True);p.add_argument('--mmdvm',type=Path,required=True)
    p.add_argument('--include',type=Path,required=True);p.add_argument('--cmake',default='cmake')
    p.add_argument('--recording',type=Path)
    a=p.parse_args();w=a.work.resolve();m=a.mmdvm.resolve();inc=a.include.resolve();b=w/'data-build';v=w/'vectors';t=ROOT/'tools/dmr'
    if w.is_relative_to(ROOT):raise SystemExit('Work must be outside source')
    w.mkdir(exist_ok=True,parents=True)
    pin=json.loads((t/'PINNED.json').read_text())
    assert subprocess.check_output(['git','-C',str(m),'rev-parse','HEAD'],text=True).strip()==pin['mmdvm_oracle']['commit']
    assert sha(inc/'nlohmann/json.hpp')==pin['oracle_json_header_sha256']
    reports=[]
    def run(cmd,label=None):
        r=subprocess.run(list(map(str,cmd)),capture_output=True,text=True)
        if label:
            (w/(label+'.stderr')).write_text(r.stderr)
            (w/(label+'.stdout')).write_text(r.stdout)
        r.check_returncode()
        if label:reports.append({'case':label,'result':r.stdout.strip()});print(label+': '+r.stdout.strip(),flush=True)
        return r.stdout
    generate(v)
    run([a.cmake,'-S',t,'-B',b,'-DCMAKE_BUILD_TYPE=Release'])
    run([a.cmake,'--build',b,'-j4'])
    common=['g++','-std=c++17','-O2','-UNDEBUG','-ffunction-sections','-fdata-sections','-Wl,--gc-sections','-I'+str(ROOT/'native/dmr'),'-I'+str(m),'-I'+str(inc)]
    run(common+[t/'data_test.cpp',*[m/(x+'.cpp') for x in ['BPTC19696','Hamming','DMRSlotType','Golay2087','Utils']],b/'dmr/libzare_dmr.a',b/'dmr/libzare_dmr_aes.a','-lm','-o',w/'data-test'])
    run([w/'data-test',v],'data-unit')
    for profile in ['', 'length-delimited-', 'private-valid-', 'private-length-delimited-', 'dsms-', 'hsms-', 'dsms-private-', 'hsms-private-']:
      for mode in ['ms','bs']:
        name=profile+mode
        fmt=3 if profile.startswith('dsms') else 4 if profile.startswith('hsms') else 2
        for chunk in [1,4096]:run([b/'dmr_data_engine_test',v/('generated-'+name+'.dis'),chunk,mode,fmt],f'data-dis-{name}-{chunk}')
        for rate in [1024000,2048000]:
            iq=w/f'data-{name}-{rate}.cu8';samples=modulate(v/('generated-'+name+'.dis'),iq,rate,100000)
            results=[]
            for chunk in [4096,16384]:
                dest=w/f'data-{name}-{rate}-{chunk}.jsonl';origin=2**32+17
                result=json.loads(run([b/'dmr_data_probe',iq,rate,433000000,433100000,dest,chunk,origin],f'data-iq-{name}-{rate}-{chunk}'))
                rows=[json.loads(x) for x in dest.read_text().splitlines()]
                assert result['messages']==3 and len(rows)==3 and result['voiceFrames']==0,(result,rows)
                for row in rows:
                    assert row['text']=='DATA TEST 001' and row['source']==12345 and row['destination']==54321
                    assert row['format']==fmt and row['validation']==(15 if fmt==2 else 3) and row['channelHz']==433100000 and row['protection']==1
                    assert (row['slot'] is None)==(mode=='ms')
                    assert origin<=row['firstSample']<row['lastSample']<origin+samples
                results.append(dest.read_bytes())
            assert results[0]==results[1],'IQ chunking altered decoded data or source clocks'
    run([b/'dmr_data_iq_lifecycle_test',w/'data-ms-1024000.cu8'],'data-iq-lifecycle')
    rf=None
    if a.recording:
        import struct
        data=a.recording.read_bytes();h=struct.unpack('>8siqiqq?iiii?i?i',data[:67])
        magic,rate,center,gain,start,samples,test,mode,nfm,am,ssb,sql,threshold,agc,offset=h
        assert magic==b'ASDRIQ02' and 0<samples<=rate*60 and len(data)==67+samples*2
        raw=w/'private-sms.cu8';raw.write_bytes(data[67:]);rfs=[];outs=[]
        for chunk in [4096,16384]:
            out=w/f'private-sms-{chunk}.jsonl'
            rfs.append(json.loads(run([b/'dmr_data_probe',raw,rate,center,center+offset,out,chunk],f'data-real-rf-{chunk}')))
            outs.append(out.read_bytes())
        assert rfs[0]==rfs[1] and outs[0]==outs[1]
        rf={'recordingSha256':sha(a.recording),'rate':rate,'centerHz':center,'samples':samples,'gainIndex':gain,'agcRequested':agc,'result':rfs[0], 'scope':'Actual captured RF replayed on host; no Android/phone test. Recording and derivatives excluded from source.'}
    fixtures=[{'file':x.name,'sha256':sha(x)} for x in sorted(v.glob('*')) if x.is_file()]
    result={'scope':'Host/generated fixtures; real RF only when separately identified. No APK or phone execution.', 'tests':reports,'fixtures':fixtures,'realRf':rf}
    (w/'DATA_RESULT.json').write_text(json.dumps(result,indent=2)+'\n')
if __name__=='__main__':main()
