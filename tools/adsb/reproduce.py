#!/usr/bin/env python3
"""Offline rebuild of pinned external oracle; fixture synthesis + comparison.
Needs cc, NumPy 2.3.5, SciPy 1.17.0 (test only). No network/USB required.
Dump1090 consumes exactly 2 MHz; SciPy rational conversion 125/128 adapts only
its input. Zare directly decodes the original 2.048 MHz captures.
"""
from pathlib import Path
import tempfile, subprocess, tarfile, hashlib,json
import numpy as np
from scipy.signal import resample_poly
ROOT=Path(__file__).resolve().parents[2]
TOOLS=ROOT/'tools/adsb';FIX=ROOT/'core/src/test/resources/decoders/adsb'
PIN='efe64db3c6ba1520291331628a33c1e208e851a6'
subprocess.run(['python3',str(TOOLS/'make_fixtures.py')],check=True)
with tempfile.TemporaryDirectory(prefix='adsb-oracle-') as td:
 td=Path(td)
 with tarfile.open(TOOLS/'vendor/dump1090-efe64db.tar.gz') as archive: archive.extractall(td,filter='data')
 upstream=td/f'dump1090-{PIN}'
 subprocess.run(['cc','-O2','-ffunction-sections','-fdata-sections','-I',str(TOOLS),'-I',str(upstream),str(TOOLS/'oracle.c'),'-Wl,--gc-sections','-lm','-lpthread','-o',str(td/'oracle')],check=True)
 expected=[x.upper() for x in (FIX/'published.hex').read_text().splitlines()]
 results=[]
 for name in ['clean-2000000','clean-2048000','impaired-2048000','stress-2048000']:
  raw=(FIX/f'{name}.cu8').read_bytes()
  if '2048000' in name:
   iq=np.frombuffer(raw,dtype=np.uint8).astype(float).reshape(-1,2)-127.5
   raw=np.clip(np.rint(resample_poly(iq,125,128,axis=0)+127.5),0,255).astype(np.uint8).tobytes()
  path=td/'input.cu8';path.write_bytes(raw)
  answer=subprocess.check_output([str(td/'oracle'),str(path)]).decode()
  got=[x.strip('*;').upper() for x in answer.splitlines()]
  if 'stress' not in name: assert got==expected,(name,got)
  else: assert all(x in expected for x in got)
  (FIX/f'{name}.oracle.avr').write_text(answer)
  results.append(dict(file=name,frames=len(got),expected=5,comparison='exact' if got==expected else 'sensitivity-limit-subset',oracleInputSha256=hashlib.sha256(raw).hexdigest()))
 (FIX/'ORACLE.json').write_text(json.dumps(dict(dump1090Commit=PIN,errorCorrection=False,numpy=np.__version__,results=results),indent=2)+'\n')
 print(json.dumps(results,indent=2))
