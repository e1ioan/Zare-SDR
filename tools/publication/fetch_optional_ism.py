#!/usr/bin/env python3
"""Check optional local recordings; --download explicitly fetches pinned bytes.
No license grant is implied. Never include these bytes in public source/APKs.
After fetching, run tools/ism/reproduce.py to regenerate derived test fixtures.
"""
import argparse
import hashlib
import json
from pathlib import Path
import urllib.request

ROOT = Path(__file__).resolve().parents[2]

def digest(p):
    return hashlib.sha256(p.read_bytes()).hexdigest()

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--download', action='store_true')
    args = parser.parse_args()
    manifest = json.loads((ROOT/'tools/publication/optional-ism-captures.json').read_text())
    missing = []
    for item in manifest['files']:
        path = ROOT/item['path']
        if path.exists():
            if digest(path) != item['sha256']:
                raise SystemExit('Existing file hash mismatch; not overwriting: '+item['path'])
        elif args.download:
            data = urllib.request.urlopen(item['url'], timeout=60).read()
            if len(data) != item['bytes'] or hashlib.sha256(data).hexdigest() != item['sha256']:
                raise SystemExit('Downloaded file hash mismatch: '+item['path'])
            path.parent.mkdir(parents=True, exist_ok=True)
            temp = path.with_suffix('.download')
            temp.write_bytes(data)
            temp.replace(path)
        else:
            missing.append(item['path'])
    if missing:
        raise SystemExit('Optional recordings missing. Use --download to fetch for local testing.\n'+'\n'.join(missing))
    print('PASS: six pinned originals verified. Regenerate derivatives with tools/ism/reproduce.py.')

if __name__ == '__main__':
    main()
