#!/usr/bin/env python3
"""Rebuild pinned GPL test-only oracle and fixtures offline. No runtime linkage.
Requires cc, NumPy/SciPy as pinned in requirements-test.txt.
"""
from pathlib import Path
import tarfile,tempfile,subprocess,re,json,wave,hashlib
import numpy as np
from scipy.signal import resample_poly
from scipy.io import wavfile
ROOT=Path(__file__).resolve().parents[2];TOOLS=ROOT/'tools/rs41';DEST=ROOT/'core/src/test/resources/decoders/rs41'
PIN='89b1ea7f3371d99c630f6734c42014d88e667853'
def digest(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def crc(b):
 r=65535
 for v in b:
  r^=v<<8
  for _ in range(8):r=((r<<1)^0x1021 if r&0x8000 else r<<1)&65535
 return r
def tsv(rows):return ''.join('\t'.join(str(x[k]) for k in ['id','frame','lat','lon','alt','vel_h','heading','vel_v','sats'])+'\n' for x in rows)
def main():
 with tempfile.TemporaryDirectory(prefix='rs41-oracle-') as td:
  td=Path(td)
  with tarfile.open(TOOLS/'vendor/RS-89b1ea7.tar.gz') as t:t.extractall(td,filter='data')
  upstream=td/f'RS-{PIN}';mod=upstream/'demod/mod';oracle=td/'rs41mod';encoder=td/'encode'
  subprocess.run(['cc','-O2','-DINCLUDESTATIC',str(mod/'rs41mod.c'),str(mod/'demod_mod.c'),'-lm','-o',str(oracle)],check=True)
  subprocess.run(['cc','-O2','-I',str(mod),str(TOOLS/'encode.c'),'-o',str(encoder)],check=True)
  published=re.findall(r'^\d\) ([0-9a-f]{640,1036})$',(upstream/'rs41/rs41.txt').read_text(),re.M)
  (DEST/'published.hex').write_text('\n'.join(published)+'\n')
  def reference(args):
   text=subprocess.check_output([str(oracle),'--json','--ecc',*args],stderr=subprocess.DEVNULL).decode()
   return [json.loads(x) for x in text.splitlines() if x.startswith('{')]
  rows=reference(['--rawhex',str(DEST/'published.hex')]);assert len(rows)==2
  (DEST/'published.oracle.jsonl').write_text(''.join(json.dumps(x)+'\n' for x in rows))
  (DEST/'published.oracle.tsv').write_text(tsv(rows))
  for original in sorted((upstream/'rs41/wav').glob('*.wav')):
   name='real-'+original.stem;path=DEST/(name+'.wav')
   with wave.open(str(original)) as w:params=w.getparams();audio=w.readframes(12*w.getframerate())
   with wave.open(str(path),'wb') as w:w.setparams(params);w.writeframes(audio)
   rows=reference(['-i',str(path)]);assert len(rows)==12
   (DEST/(name+'.oracle.jsonl')).write_text(''.join(json.dumps(x)+'\n' for x in rows))
   (DEST/(name+'.oracle.tsv')).write_text(tsv(rows))
  subprocess.run(['python3',str(TOOLS/'make_fixtures.py')],check=True)
  for path in sorted(DEST.glob('*.cu8')):
   rate=int(path.stem.split('-')[-1]);x=np.frombuffer(path.read_bytes(),np.uint8).astype(float).reshape(-1,2)-127.5
   # Independent test-only FM frontend: SciPy rational decimation then discriminator.
   z=resample_poly(x[:,0]+1j*x[:,1],3,64 if rate==1024000 else 128)
   a=np.angle(z[1:]*np.conj(z[:-1]));a-=np.mean(a)
   wav=td/'fm.wav';wavfile.write(str(wav),48000,a.astype(np.float32))
   rows=reference([str(wav)]);assert [(x['id'],x['frame']) for x in rows]==[('K1930293',5910),('K4020244',5014)]
   path.with_suffix('.oracle.jsonl').write_text(''.join(json.dumps(x)+'\n' for x in rows));path.with_suffix('.oracle.tsv').write_text(tsv(rows))
  # Mutated protocol vectors encoded using the independent external RS encoder.
  def encode(b):return bytes.fromhex(subprocess.check_output([str(encoder)],input=b.hex()+'\n',text=True).strip())
  base=encode(bytes.fromhex(published[0]));variants={}
  def variant(name,change,refresh=None):
   b=bytearray(base);change(b)
   if refresh:
    at,n=refresh;b[at+2+n:at+4+n]=crc(b[at+2:at+2+n]).to_bytes(2,'little')
   variants[name]=encode(b).hex()
  variant('bad-position-crc',lambda b:b.__setitem__(276,b[276]^1))
  variant('bad-identity-crc',lambda b:b.__setitem__(61,b[61]^1))
  variant('bad-gps-crc',lambda b:b.__setitem__(149,b[149]^1))
  variant('zero-ecef',lambda b:b.__setitem__(slice(276,288),bytes(12)),(274,21))
  variant('no-satellites',lambda b:b.__setitem__(294,0),(274,21))
  variant('unknown-block',lambda b:b.__setitem__(274,0x7e))
  variant('bad-tlv-length',lambda b:b.__setitem__(275,255))
  variant('invalid-serial',lambda b:b.__setitem__(61,32),(57,40))
  variant('no-calibration',lambda b:b.__setitem__(82,255),(57,40))
  full=bytearray(base+bytes(198));full[500]=1
  variants['nonzero-shortening']=encode(full)[:320].hex()
  (DEST/'variants.tsv').write_text(''.join(k+'\t'+v+'\n' for k,v in variants.items()))
  prov=dict(referenceRepository='https://github.com/rs1729/RS',commit=PIN,license='GPL-3.0 test only',
    runtime='Original Kotlin; no GPL runtime dependency',sourceArchiveSha256=digest(TOOLS/'vendor/RS-89b1ea7.tar.gz'),
    recordings='First 12 seconds, unchanged samples, of upstream rs41/wav files; mono 8-bit 48000 Hz FM audio, not IQ',
    iq='Synthetic CU8 GFSK from external standard/extended wire frames, 2400 Hz deviation, exact declared rate. Independent oracle uses SciPy FM frontend, not Zare frontend.',
    impairments='impaired-1024000: +1800 Hz carrier, +30 ppm bit clock, Gaussian complex noise sigma=7 counts, magnitude=70 counts',
    files=[dict(file=p.name,bytes=p.stat().st_size,sha256=digest(p)) for p in sorted(DEST.iterdir()) if p.is_file() and p.name!='PROVENANCE.json'])
  (DEST/'PROVENANCE.json').write_text(json.dumps(prov,indent=2)+'\n')
  print('PASS: oracle compiled, 24 real recording frames, 2 published vectors, 6 synthetic IQ frames, external-FEC variants reproduced')
if __name__=='__main__':main()
