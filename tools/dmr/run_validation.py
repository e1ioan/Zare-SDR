#!/usr/bin/env python3
"""Pinned headless DMR qualification; external recordings/oracles stay OUTSIDE source.
Requires CMake >=3.22, g++, gcc, git, Java/Javac 17; explicit --download consent.
"""
import argparse, hashlib, json, os, shutil, subprocess, urllib.request
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]
PIN=json.loads((Path(__file__).with_name('PINNED.json')).read_text())
def sha(p): return hashlib.sha256(p.read_bytes()).hexdigest()
def run(args,**kwargs):
    return subprocess.run(list(map(str,args)),check=True,**kwargs)
def checkout(name,work):
    spec=PIN[name];dest=work/name
    if not (dest/'.git').exists():
        run(['git','init','-q',dest]);run(['git','-C',dest,'remote','add','origin',spec['repository']])
        run(['git','-C',dest,'fetch','-q','--depth','1','origin',spec['commit']])
        run(['git','-C',dest,'checkout','-q',spec['commit']])
    actual=subprocess.check_output(['git','-C',str(dest),'rev-parse','HEAD'],text=True).strip()
    if actual!=spec['commit']:raise RuntimeError('Wrong oracle revision '+name)
    return dest
def fetch(url,path,expected=None):
    if not path.exists():
        with urllib.request.urlopen(url) as response:path.write_bytes(response.read())
    if expected and sha(path)!=expected:raise RuntimeError('Checksum mismatch '+str(path))
def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--work',required=True,type=Path);ap.add_argument('--download',action='store_true')
    ap.add_argument('--cmake',default='cmake');ap.add_argument('--javac',default='javac');ap.add_argument('--java',default='java')
    args=ap.parse_args();work=args.work.resolve()
    if work.is_relative_to(ROOT):raise SystemExit('Work directory must be outside published source')
    work.mkdir(parents=True,exist_ok=True)
    for f in PIN['files']:
        if sha(ROOT/f['path'])!=f['sha256']:raise RuntimeError('Modified vendored file '+f['path'])
    if not args.download:raise SystemExit('Use --download to obtain the non-bundled test-only fixture and oracles')
    fixture=work/PIN['fixture']['name'];c=PIN['dsdcc']['commit']
    fetch(f'https://raw.githubusercontent.com/f4exb/dsdcc/{c}/samples/{fixture.name}',fixture,PIN['fixture']['sha256'])
    build=work/'build'
    run([args.cmake,'-S',ROOT/'tools/dmr','-B',build]);run([args.cmake,'--build',build,'-j','4'])
    run([build/'dmr_engine_test',fixture])
    results=[]
    for chunk in [1,4096]:
        prefix=work/f'chunk{chunk}'
        with (work/f'chunk{chunk}-result.json').open('w') as out:
            run([build/'dmr_probe',fixture,prefix,chunk],stdout=out)
        results.append(json.loads((work/f'chunk{chunk}-result.json').read_text()))
    expected=PIN['qualification_expected']
    if any(result!=expected['input'] for result in results):
        raise RuntimeError('Known fixture counters changed; investigate before updating the golden results')
    if sha(work/'chunk1.slot2.s16')!=expected['pcmSha256']:
        raise RuntimeError('Known fixture speech PCM changed')
    for slot in [1,2]:
        if sha(work/f'chunk1.slot{slot}.s16')!=sha(work/f'chunk4096.slot{slot}.s16'):
            raise RuntimeError('Fragmentation changes PCM')
    mmdvm=checkout('mmdvm_oracle',work)
    inc=work/'include/nlohmann';inc.mkdir(parents=True,exist_ok=True)
    fetch('https://raw.githubusercontent.com/nlohmann/json/v3.12.0/single_include/nlohmann/json.hpp',inc/'json.hpp',PIN['oracle_json_header_sha256'])
    run(['g++','-std=c++17','-O2','-ffunction-sections','-fdata-sections','-Wl,--gc-sections',f'-I{mmdvm}',f'-I{work}/include',ROOT/'tools/dmr/mmdvm_oracle.cpp',*[mmdvm/(s+'.cpp') for s in ['DMREmbeddedData','DMRLC','Hamming','CRC','Utils']],'-o',work/'mmdvm-oracle'])
    lc=run([work/'mmdvm-oracle',work/'chunk1.jsonl'],capture_output=True,text=True)
    print(lc.stdout,end='')
    if lc.stdout.strip()!=f"independent LC matches={expected['lcMatches']} rejected={expected['lcRawRejected']} repaired={expected['lcRepairedVerified']}":
        raise RuntimeError('Independent LC qualification count changed')
    jmbe=checkout('jmbe_oracle',work);deps=work/'jars';deps.mkdir(exist_ok=True)
    urls={
      'JTransforms.jar':'com/github/wendykierp/JTransforms/3.1/JTransforms-3.1.jar',
      'JLargeArrays.jar':'pl/edu/icm/JLargeArrays/1.6/JLargeArrays-1.6.jar',
      'slf4j-api.jar':'org/slf4j/slf4j-api/2.0.17/slf4j-api-2.0.17.jar',
      'commons-math3.jar':'org/apache/commons/commons-math3/3.5/commons-math3-3.5.jar'}
    for jar in PIN['test_jars']:fetch('https://repo.maven.apache.org/maven2/'+urls[jar['name']],deps/jar['name'],jar['sha256'])
    classes=work/'classes';classes.mkdir(exist_ok=True)
    sources=sorted((jmbe/'api/src/main/java').rglob('*.java'))+sorted((jmbe/'codec/src/main/java').rglob('*.java'))+[ROOT/'tools/dmr/VocoderOracle.java']
    source_list=work/'sources.txt';source_list.write_text('\n'.join(map(str,sources)))
    run([args.javac,'-cp',str(deps/'*'),'-d',classes,'@'+str(source_list)])
    ambe=run([args.java,'-cp',str(deps/'*')+os.pathsep+str(classes),'VocoderOracle',work/'chunk1.ambe.csv',work/'jmbe-reference.s16'],capture_output=True,text=True)
    print(ambe.stdout,end='')
    if ambe.stdout.strip()!=f"JMBE exact nine-parameter frame matches={expected['ambeParameterMatches']} unreliable={expected['unreliableAmbeFrames']}":
        raise RuntimeError('Independent vocoder qualification count changed')
    report={'stage':'backend spike only; no phone/live/IQ/service-playback acceptance',
            'fixtureSha256':sha(fixture),'fragmentationPcmSha256':sha(work/'chunk1.slot2.s16'),
            'input':results[0],'fragmentation':results[1],
            'lcOracle':{'rawMatches':expected['lcMatches'],'rawRejected':expected['lcRawRejected'],'repairedIndependentlyReencodedWithin3Bits':expected['lcRepairedVerified']},
            'intentionalGoldenChange':PIN.get('qualification_change'),
            'independentReferences':['MMDVMHost LC/FEC','JMBE AMBE frame parameters and reference synthesis'],
            'listeningAcceptance':'pending human listening; independent frame agreement is not a listening test',
            'goldenExpectations':'passed: fixed fixture counters, PCM hash and independent oracle counts',
            'lifecycle':'passed: terminal/idempotent EOF, reset to resume, drain accepted audio, bounded queue and source/codec indices'}
    (work/'RESULT.json').write_text(json.dumps(report,indent=2)+'\n')
    print(json.dumps(report,indent=2))
if __name__=='__main__':main()
