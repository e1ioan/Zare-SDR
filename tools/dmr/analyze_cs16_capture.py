#!/usr/bin/env python3
"""Private native-CS16 SigMF diagnostic. No keys or inferred plaintext.
Inputs are extracted recording.sigmf-data and recording.sigmf-meta.
Requires NumPy; --offline additionally requires SciPy. Outputs stay outside source.
"""
import argparse,hashlib,json,subprocess
from pathlib import Path
import numpy as np
ROOT=Path(__file__).resolve().parents[2]
def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('data',type=Path);p.add_argument('metadata',type=Path)
    p.add_argument('--build',required=True,type=Path);p.add_argument('--work',required=True,type=Path)
    p.add_argument('--offline',action='store_true');a=p.parse_args();w=a.work.resolve()
    if w.is_relative_to(ROOT):p.error('work must be outside source')
    w.mkdir(parents=True,exist_ok=True);m=json.loads(a.metadata.read_text())
    assert m['global']['core:datatype']=='ci16_le' and a.data.stat().st_size%4==0
    rate=int(m['global']['core:sample_rate']);center=int(m['captures'][0]['core:frequency'])
    offset=int(m['global'].get('zare:receiver',{}).get('offsetHz',0))
    x=np.fromfile(a.data,'<i2').reshape(-1,2)
    assert 0<len(x)<=rate*60
    report=dict(scope='Real RF, host diagnostic only; no key supplied; not successful decryption or phone acceptance',
        dataSha256=hashlib.sha256(a.data.read_bytes()).hexdigest(),rate=rate,centerHz=center,channelHz=center+offset,
        complexSamples=len(x),durationSeconds=len(x)/rate,minCode=int(x.min()),maxCode=int(x.max()),
        signed16EndpointComponentPercent=float(np.mean((x==-32768)|(x==32767))*100),
        interpretation='No validated PI metadata means no supported key/IV binding. Do not bypass privacy checks. Zero signed-code endpoint hits does not exclude earlier analog overload.')
    cmd=[str((a.build/'dmr_capture_probe').resolve()),str(a.data.resolve()),str(rate),str(center),str(center+offset),str(w/'production.dis')]
    r=subprocess.run(cmd,capture_output=True,text=True,check=True)
    (w/'production.log').write_text(r.stdout);(w/'production.stderr').write_text(r.stderr)
    report['production']=r.stdout.strip()
    if a.offline:
        from scipy.signal import resample_poly,firwin,fftconvolve
        z=(x[:,0].astype(float)+1j*x[:,1])/32768
        if offset:z*=np.exp(-2j*np.pi*offset*np.arange(len(z))/rate)
        import math
        g=math.gcd(rate,48000);z=resample_poly(z,48000//g,rate//g)
        z=fftconvolve(z,firwin(129,6500,fs=48000),mode='same')
        fm=np.angle(z[1:]*z[:-1].conj())*48000/(2*np.pi)
        raw=w/'offline.dis';np.clip(fm*32768/4000,-32760,32760).astype('<i2').tofile(raw)
        r=subprocess.run([str((a.build/'dmr_probe').resolve()),str(raw),str(w/'offline')],capture_output=True,text=True,check=True)
        report['offline']=r.stdout.strip()
        report['offlineMethod']='Float64 IQ -> scipy resample_poly 48k -> FIR129 Blackman 6.5kHz same-convolution -> phase difference; unchanged protocol decoder. Diagnostic only, approximate times, no packet repair.'
        subprocess.run([str((a.build/'dmr_data_dis_burst_probe').resolve()),str(raw),str(w/'offline-bursts.csv')],capture_output=True,text=True,check=True)
    (w/'CAPTURE_RESULT.json').write_text(json.dumps(report,indent=2)+'\n')
    print(json.dumps(report,indent=2))
if __name__=='__main__':main()
