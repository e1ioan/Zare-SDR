#!/usr/bin/env python3
"""Offline pinned external oracle, captured RF conversion and field expectations.
Requires CMake, cc, NumPy/SciPy; no RTL device/network/runtime linkage.
"""
from pathlib import Path
import os,json,hashlib,tarfile,tempfile,subprocess,shutil
import numpy as np
from scipy.signal import resample_poly
ROOT=Path(__file__).resolve().parents[2];TOOLS=ROOT/'tools/ism';DEST=ROOT/'core/src/test/resources/decoders/ism'
PIN='f35183aaf1d2d905d422fd70bcae4eb7349d6186'
PROTOCOLS={'nexus':19,'rubicson':2,'bresser':52,'wh2':18,'wh2a':18,'wh5':18}
def digest(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def crc(b,initial=0):
 c=initial
 for v in b:
  c^=v
  for _ in range(8):c=((c<<1)^0x31 if c&128 else c<<1)&255
 return c
def main():
 cmake=os.environ.get('CMAKE') or shutil.which('cmake')
 if not cmake:raise SystemExit('Set CMAKE or install CMake')
 with tempfile.TemporaryDirectory(prefix='ism-oracle-') as td:
  td=Path(td)
  with tarfile.open(TOOLS/'vendor/rtl_433-f35183a.tar.gz') as t:t.extractall(td,filter='data')
  src=td/f'rtl_433-{PIN}';build=td/'build'
  subprocess.run([cmake,'-S',str(src),'-B',str(build),'-DENABLE_RTLSDR=OFF','-DENABLE_SOAPYSDR=OFF','-DBUILD_TESTING=OFF','-DCMAKE_BUILD_TYPE=Release'],check=True,stdout=subprocess.DEVNULL)
  subprocess.run([cmake,'--build',str(build),'-j2'],check=True,stdout=subprocess.DEVNULL)
  oracle=build/'src/rtl_433';records=[];expected=[]
  def oracle_file(path,rate,protocol):
   s=subprocess.check_output([str(oracle),'-r',str(path),'-s',str(rate),'-R',str(protocol),'-F','json'],stderr=subprocess.DEVNULL).decode()
   return [json.loads(x) for x in s.splitlines() if x.startswith('{')]
  for name,protocol in PROTOCOLS.items():
   original=TOOLS/'vendor/captures'/f'{name}.cu8';originalRows=oracle_file(original,250000,protocol)
   if name=='wh5':assert not originalRows # incompatible Rosenborg encoding, not an implausible WH5 reading
   else:assert originalRows
   b=np.frombuffer(original.read_bytes(),np.uint8).astype(float).reshape(-1,2)-127.5
   rates=[1024000,2048000] if name in ['nexus','wh2'] else [1024000]
   for rate in rates:
    x=resample_poly(b,rate//2000,125,axis=0)
    out=np.clip(np.rint(x+127.5),0,255).astype(np.uint8)
    filename=f'{name}-{rate}.cu8';path=DEST/filename;path.write_bytes(out.tobytes())
    rows=oracle_file(path,rate,protocol)
    def fields(x):return {k:v for k,v in x.items() if k!='time'}
    assert [fields(x) for x in rows]==[fields(x) for x in originalRows],(filename,rows,originalRows)
    path.with_suffix('.oracle.jsonl').write_text(''.join(json.dumps(x)+'\n' for x in rows))
    if rows:
     x=rows[0];temp=x.get('temperature_C',(x.get('temperature_F',32)-32)*5/9)
     expected.append('\t'.join(str(v) for v in [filename,x['model'],x['id'],x.get('channel','-'),temp,x.get('humidity','-'),x.get('battery_ok','-')]))
    records.append(dict(file=filename,rate=rate,format='CU8',sourceFile=original.name,sourceSha256=digest(original),sha256=digest(path),expectedReports=len(rows),synthetic=False,conversion='SciPy rational resampling from original 250 kHz capture; no frequency translation'))
   # Bit-level reference vectors from observed complete physical rows; -y uses native PWM inversion.
  vectors=[('nexus',19,36,'B510BEF470',3),('rubicson',2,38,'4B810CF474',3),('bresser',52,41,'17260C408900',3),('wh2',18,48,'FF4D10F62138',1),('wh2a',18,55,'FE80C1BE6CAA14',1)]
  # Supplemental correct WH5 and TFA frames, validated by the independent decoder.
  def fine(name,n,pre,payload):
   data=bytes(payload);data+=bytes([crc(data)])
   if n==55:data+=bytes([sum(data)&255])
   bitstring='1'*pre+''.join(f'{b:08b}' for b in data)
   h=f'{int(bitstring,2)<<(8*((len(bitstring)+7)//8)-len(bitstring)):0{2*((len(bitstring)+7)//8)}X}'
   vectors.append((name,18,n,h,1))
  fine('wh5-positive',47,7,[0x42,0xa2,0x90,52])
  fine('tfa-positive',55,7,[0x43,0xb2,0x5b,255])
  lines=[]
  for name,protocol,n,h,reps in vectors:
   oracleHex=h
   if name=='bresser':oracleHex=bytes(v^255 for v in bytes.fromhex(h)).hex() # native PWM bit convention
   codes=' '.join('{'+str(n)+'}'+oracleHex for _ in range(reps))
   s=subprocess.check_output([str(oracle),'-R',str(protocol),'-y',codes,'-F','json'],stderr=subprocess.DEVNULL).decode()
   rows=[json.loads(x) for x in s.splitlines() if x.startswith('{')];assert rows,(name,s)
   x=rows[0];temp=x.get('temperature_C',(x.get('temperature_F',32)-32)*5/9)
   lines.append('\t'.join(str(v) for v in [name,n,h,reps,x['model'],x['id'],x.get('channel','-'),temp,x.get('humidity','-'),x.get('battery_ok','-')]))
  (DEST/'vectors.tsv').write_text('\n'.join(lines)+'\n');(DEST/'expected.tsv').write_text('\n'.join(expected)+'\n')
  prov=dict(oracleRepository='https://github.com/merbanan/rtl_433',oracleCommit=PIN,oracleSourceSha256=digest(TOOLS/'vendor/rtl_433-f35183a.tar.gz'),
    captures=json.loads((TOOLS/'vendor/captures/SOURCES.json').read_text()),referenceOnly=True,runtime='Original Kotlin; no rtl_433 runtime adoption',
    nominalTestCenterHz=433920000,centerCaveat='Filenames/readmes declare 433.92 MHz where available. Old generic gfile names do not prove hardware center; use nominal test metadata, not a calibrated transmitter frequency.',
    records=records,files=[dict(file=p.name,sha256=digest(p),bytes=p.stat().st_size) for p in sorted(DEST.iterdir()) if p.is_file() and p.name!='PROVENANCE.json'])
  (DEST/'PROVENANCE.json').write_text(json.dumps(prov,indent=2)+'\n')
  print(f'PASS: {len(records)} IQ fixtures match pinned rtl_433, {len(vectors)} externally checked protocol vectors')
if __name__=='__main__':main()
