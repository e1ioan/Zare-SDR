#!/usr/bin/env python3
"""Generated AIS GMSK fixtures, published test identities; no operator RF.
Uses the already pinned gr-ais framing helpers and existing generated payloads.
"""
from pathlib import Path
import ast,hashlib,json,tarfile,tempfile
import numpy as np
from scipy.signal import resample_poly
ROOT=Path(__file__).resolve().parents[2];OUT=ROOT/'core/src/test/resources/decoders/ais/recovery';OUT.mkdir(exist_ok=True)
archive=ROOT/'tools/ais/vendor/gr-ais-test-source.tar.gz'
assert hashlib.sha256(archive.read_bytes()).hexdigest()=='2c00844f492b8abb371853ba8a67e18c8493907d8363febe51dd9869fda23164'
with tempfile.TemporaryDirectory()as tmp:
 with tarfile.open(archive)as tar:tar.extractall(tmp,filter='data')
 helper=next(Path(tmp).rglob('qa_common.py'))
 assert hashlib.sha256(helper.read_bytes()).hexdigest()=='1203688de5809cd7387de00bd0425fc4353d6336102f2924fc1dcc62086faab7'
 names={'crc16_x25','bits_lsb_first','stuff_bits','nrzi_encode','hdlc_frame'};env={}
 tree=ast.parse(helper.read_text());exec(compile(ast.Module(body=[n for n in tree.body if isinstance(n,ast.FunctionDef)and n.name in names],type_ignores=[]),'<pinned gr-ais helpers>','exec'),env)
records=json.loads((ROOT/'core/src/test/resources/decoders/ais/messages.json').read_text())
selected=[records[i]for i in [3,12,5,15]];rate=1024000;lastEnd=0
for bad in [False,True]:
 rng=np.random.default_rng(64110);iq=np.zeros(int(rate*.4),np.complex128)
 for index,d in enumerate(selected):
  wire=bytearray.fromhex(d['wire_hex'])
  if bad:wire[6]^=1
  flag=[0,1,1,1,1,1,1,0]
  levels=env['nrzi_encode']([0,1]*16+flag+env['stuff_bits'](env['bits_lsb_first'](wire))+flag)
  sps=40;t=np.arange(-2*sps,2*sps+1)/sps;sigma=np.sqrt(np.log(2))/(2*np.pi*.4)
  g=np.exp(-t*t/(2*sigma*sigma));g/=g.sum()
  shaped=np.convolve(np.repeat(2*np.array(levels)-1,sps),g,mode='full')
  b=np.exp(1j*np.cumsum(shaped)*np.pi/(2*sps));b=resample_poly(b,8,3)
  start=int((.05+index*.08)*rate);offset=(-25000 if d['channel']=='A' else 25000)+[1300,-1100,1450,-1350][index]
  b*=.03*np.exp(2j*np.pi*offset*np.arange(len(b))/rate+1j*.7)
  iq[start:start+len(b)]+=b;lastEnd=start+len(b)
 iq+=.025*(rng.standard_normal(len(iq))+1j*rng.standard_normal(len(iq)))
 raw=np.column_stack([iq.real,iq.imag]);raw=np.clip(np.rint(127.5+127.5*raw),0,255).astype('uint8')
 (OUT/('bad-crc.cu8'if bad else'weak-offset.cu8')).write_bytes(raw.tobytes())
(OUT/'expected.tsv').write_text(''.join(d['channel']+'\t'+d['wire_hex']+'\n'for d in selected))
(OUT/'PROVENANCE.json').write_text(json.dumps(dict(synthetic=True,generator='tools/ais/make_recovery_fixtures.py',sampleRate=rate,seed=64110,lastBurstEndComplex=lastEnd,grAisArchiveSha256=hashlib.sha256(archive.read_bytes()).hexdigest(),files={p.name:hashlib.sha256(p.read_bytes()).hexdigest()for p in OUT.glob('*.cu8')}),indent=2)+'\n')
