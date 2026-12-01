#!/usr/bin/env python3
"""Private ASDRIQ02 data capture evidence. Outputs contain user IDs/payload bits;
keep --work outside source. This does NOT promote partial packets to messages.
"""
import argparse,binascii,csv,hashlib,json,struct,subprocess
from pathlib import Path
import numpy as np
ROOT=Path(__file__).resolve().parents[2]
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('recording',type=Path);p.add_argument('--build',type=Path,required=True);p.add_argument('--work',type=Path,required=True)
a=p.parse_args();w=a.work.resolve();assert not w.is_relative_to(ROOT);w.mkdir(parents=True,exist_ok=True)
b=a.recording.read_bytes();h=struct.unpack('>8siqiqq?iiii?i?i',b[:67])
magic,rate,center,gain,start,samples,test,mode,nfm,am,ssb,sql,threshold,agc,offset=h
assert magic==b'ASDRIQ02' and rate in [1024000,2048000] and 0<samples<=rate*60 and len(b)==67+2*samples
raw=w/'private-input.cu8';raw.write_bytes(b[67:]);out=w/'private-bursts.csv'
subprocess.run([str((a.build/'dmr_data_burst_probe').resolve()),str(raw),str(rate),str(center),str(center+offset),str(out)],check=True,capture_output=True)
rows=list(csv.reader(out.open()));headers=[];iq=np.memmap(raw,np.uint8).reshape(-1,2)
for i,r in enumerate(rows):
    if r[5:7]!=['6','1']:continue
    hdr=bytes.fromhex(r[7]);crc=binascii.crc_hqx(hdr[:10],0)^0xffff^0xcccc
    if int.from_bytes(hdr[10:],'big')!=crc:continue
    sample=int(r[0]);at=sample+int(r[1])/3
    following=[]
    for r2 in rows[i+1:]:
        if int(r2[0])-sample>rate or r2[5]=='6':break
        if r2[2:6]==[r[2],r[3],r[4],'7']:following.append(r2)
    dpf=hdr[0]&15
    declared=((hdr[0]&0x30)|(hdr[1]&15)) if dpf in (13,14) else hdr[8]&127
    expectedEnd=at+declared*.06*rate
    begin=max(0,int(expectedEnd-.025*rate));end=min(samples,int(expectedEnd-.002*rate))
    window=iq[begin:end].astype(float)-127.5
    headers.append({'observedComplexSample':sample,'third':int(r[1]),'source':int.from_bytes(hdr[5:8],'big'),'destination':int.from_bytes(hdr[2:5],'big'),'color':int(r[4]),'slot':None if r[3]=='1' else int(r[2])+1,'dpf':hdr[0]&15,'sap':hdr[1]>>4,'declaredBlocks':declared,'observedRateHalfBlocks':len(following),'fecAcceptedBlocks':sum(x[6]=='1' for x in following),'expectedFinalBurstRmsCounts':float(np.sqrt((window*window).mean()))})
byteiq=iq.reshape(-1);block=rate//1000*2
peakRail=max(float(((v==0)|(v==255)).mean()*100) for v in np.split(byteiq[:len(byteiq)//block*block],len(byteiq)//block))
probe=subprocess.run([str((a.build/'dmr_data_probe').resolve()),str(raw),str(rate),str(center),str(center+offset),str(w/'private-events.jsonl'),'16384'],check=True,capture_output=True,text=True)
production=json.loads(probe.stdout)
report={'scope':'Actual user RF, host inspection only; accepted message count comes from production decoding, never partial payload inspection.','recordingSha256':hashlib.sha256(b).hexdigest(),'rate':rate,'frequencyHz':center+offset,'gainIndex':gain,'agcRequested':agc,'peakOneMillisecondAdcRailBytePercent':peakRail,'headers':headers,'production':production,'interpretation':'Counts and expected last-burst energy are observations, not an attribution of loss to the transmitter or receiver. Only complete integrity-checked production events are accepted; missing bytes/CRC are never synthesized.'}
(w/'CAPTURE_RESULT.json').write_text(json.dumps(report,indent=2)+'\n');print(json.dumps(report,indent=2))
