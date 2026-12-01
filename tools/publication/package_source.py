#!/usr/bin/env python3
"""Create a publication source ZIP; exclude secrets, caches, legacy handoffs,
and recordings/derived IQ whose redistribution license was not established.
"""
import argparse
from pathlib import Path
import zipfile

ROOT = Path(__file__).resolve().parents[2]

def included(path):
    rel = path.relative_to(ROOT)
    if any(p in {'build','signing','handoff','__pycache__','.gradle','.cxx','.kotlin','.git','.idea','.zare-dev','releases','validation'} for p in rel.parts):
        return False
    if path.is_symlink():
        return False
    if path.name == 'local.properties' or path.name == '.env' or (path.name.startswith('.env.') and path.name != '.env.example'):
        return False
    lower = path.name.lower().replace('_', '-')
    if any(marker in lower for marker in ('private-backup', 'signing-backup', 'keystore-backup', 'store-password', 'key-password')):
        return False
    if path.suffix.lower() in {
        '.jks','.keystore','.jceks','.bks','.p12','.pfx','.pkcs12','.pk8','.pkcs8','.pem','.key','.log','.pyc','.apk','.aab','.apks','.class','.o','.obj','.so','.a'
    }:
        return False
    if rel.parts[:4] == ('tools','ism','vendor','captures'):
        return path.name == 'SOURCES.json'
    if rel.parts[:6] == ('core','src','test','resources','decoders','ism') and path.suffix == '.cu8':
        return False
    return True

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    out = args.output.resolve()
    # Never recursively package the output or other local binary deliverables.
    if out.is_relative_to(ROOT):
        raise SystemExit('Output must be outside the source tree')
    with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
        for path in sorted(ROOT.rglob('*')):
            if path.is_file() and included(path):
                z.write(path, Path('AndroidSDR')/path.relative_to(ROOT))
    with zipfile.ZipFile(out) as z:
        assert z.testzip() is None
        assert not any('/signing/' in n or '/handoff/' in n or n.endswith(('.keystore','.jks')) for n in z.namelist())
    print(out)

if __name__ == '__main__':
    main()
