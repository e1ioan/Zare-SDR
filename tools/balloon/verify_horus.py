#!/usr/bin/env python3
"""Verify archive, provenance, local vendor patch and hashes without network access."""
import hashlib,json,tarfile,tempfile,subprocess
from pathlib import Path
root=Path(__file__).resolve().parents[2];pin=json.loads((root/'native/horus/PINNED.json').read_text())
def digest(p):return hashlib.sha256(p.read_bytes()).hexdigest()
assert digest(root/pin['archive'])==pin['archive_sha256']
with tempfile.TemporaryDirectory() as tmp:
 p=Path(tmp)
 with tarfile.open(root/pin['archive']) as a:a.extractall(p,filter='data')
 for x in pin['files']:
  original=p/('LICENSE' if x['file']=='COPYING.LESSER' else 'src/'+x['file'])
  assert digest(original)==x['upstream_sha256'],x['file']
 subprocess.run(['git','apply','--unsafe-paths','--directory='+str(p/'src'),str(root/'native/horus/upstream.patch')],check=True)
 for x in pin['files']:
  original=p/('LICENSE' if x['file']=='COPYING.LESSER' else 'src/'+x['file'])
  assert digest(original)==x['local_sha256']==digest(root/'native/horus/vendor'/x['file']),x['file']
print('PASS Horus archive, upstream/local hashes and reproducible patch')
