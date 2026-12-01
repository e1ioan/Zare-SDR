#!/usr/bin/env python3
"""Private ASDRIQ02 recording -> headless DMR/ADC/clock evidence. Never bundles IQ.
Requires NumPy test dependency, a compiled dmr_iq_probe and external --work.
"""
import argparse,csv,hashlib,json,struct,subprocess
from pathlib import Path
import numpy as np
ROOT=Path(__file__).resolve().parents[2]
HEADER=struct.Struct('>8siqiqq?iiii?i?i')
def digest(p):
 h=hashlib.sha256()
 with p.open('rb') as f:
  for b in iter(lambda:f.read(1048576),b''):h.update(b)
 return h.hexdigest()
def main():
 p=argparse.ArgumentParser(description=__doc__)
 p.add_argument('recording',type=Path);p.add_argument('--probe',required=True,type=Path);p.add_argument('--work',required=True,type=Path)
 for field in ['radio','destination','color','frames']:p.add_argument('--expect-'+field,type=int)
 a=p.parse_args();w=a.work.resolve();w.mkdir(parents=True,exist_ok=True)
 if w.is_relative_to(ROOT):raise SystemExit('Private outputs must stay outside source')
 with a.recording.open('rb') as f:
  h=HEADER.unpack(f.read(HEADER.size))
  magic,rate,center,gain,start,samples,test,mode,nfm,am,ssb,sql,threshold,agc,offset=h
  if magic!=b'ASDRIQ02' or rate not in [1024000,2048000] or not 0<samples<=rate*60 or a.recording.stat().st_size!=67+samples*2:raise SystemExit('Unsupported/malformed recording')
  raw=w/'private-input.cu8';windows=[];first=0
  with raw.open('wb') as out:
   while True:
    data=f.read((rate//10)*2)
    if not data:break
    out.write(data);iq=np.frombuffer(data,dtype=np.uint8);z=iq.astype(float)-127.5
    windows.append(dict(firstComplex=first,complexSamples=len(iq)//2,rmsIqCounts=float(np.sqrt(np.mean(z*z))),adcRailPercent=float(np.mean((iq==0)|(iq==255))*100)))
    first+=len(iq)//2
 assert first==samples
 results=[];hashes=[];rows=[]
 for chunk in [16384,4096]:
  prefix=w/('decoded-'+str(chunk));r=subprocess.run([str(a.probe.resolve()),str(raw),str(rate),str(offset),str(prefix),str(chunk),str(center)],capture_output=True,text=True,check=True)
  report=json.loads(r.stdout);results.append(report);f=Path(str(prefix)+'.csv');hashes.append(digest(f));rows=list(csv.reader(f.open()))
 assert hashes[0]==hashes[1],'Chunking changed metadata/speech/source coordinates'
 identities=sorted({(int(r[1]),int(r[2]),int(r[3])) for r in rows});calls=len({r[6] for r in rows});gaps=[];previous=None
 for r in rows:
  assert 0<=int(r[4])<samples and int(r[5]) in [0,1,2]
  if previous is not None and r[6]==previous[6]:
   lost=int(r[7])-int(previous[7])-160
   assert lost>=0 and lost%160==0
   if lost:gaps.append(dict(afterComplex=int(previous[4]),beforeComplex=int(r[4]),missingCodecFrames=lost//160,durationMs=lost/8))
  previous=r
 for i,expect in enumerate([a.expect_radio,a.expect_destination,a.expect_color]):
  if expect is not None:assert identities and all(v[i]==expect for v in identities),(identities,expect)
 if a.expect_frames is not None:assert len(rows)==a.expect_frames
 active=[x for x in windows if x['rmsIqCounts']>20]
 report=dict(scope='Captured user RF replayed on a host; not Android playback/phone listening acceptance.',recordingSha256=digest(a.recording),source=dict(rate=rate,hardwareCenterHz=center,channelHz=center+offset,complexSamples=samples,durationSeconds=samples/rate,sampleZeroUtcMillis=start,testSource=test),identities=identities,frames=len(rows),calls=calls,codecGaps=gaps,adc=dict(units='Percent of I/Q BYTE values equal to0 or255, not percent of complex samples',rmsActiveThresholdCounts=20,activeWindowRailMin=min(x['adcRailPercent'] for x in active) if active else None,activeWindowRailMax=max(x['adcRailPercent'] for x in active) if active else None,windows=windows),nativeRuns=results,fragmentationCsvSha256=hashes[0],limits='ADC rail occupancy is a clipping indicator, not calibrated RF strength/SNR; residual rejected signaling stays muted. No playback device was operated.')
 (w/'RECORDING_RESULT.json').write_text(json.dumps(report,indent=2)+'\n')
 print(json.dumps({k:report[k] for k in ['recordingSha256','source','identities','frames','calls','codecGaps','nativeRuns']},indent=2))
if __name__=='__main__':main()
