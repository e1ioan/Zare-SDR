#!/usr/bin/env python3
"""Check the pristine upstream tree, reused libusb and generated firmware bytes."""
import argparse
import hashlib
import json
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[2]
def sha(data): return hashlib.sha256(data).hexdigest()
def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--firmware', type=Path, help='Optional newly built fw_common.bin to compare')
    p.add_argument('--archive', type=Path, help='Optional downloaded OpenRSP release archive')
    a = p.parse_args()
    pin = json.loads((ROOT/'tools/rsp/PINNED.json').read_text())
    for name, expected in pin['vendored_files_sha256'].items():
        assert sha((ROOT/name).read_bytes()) == expected, 'Source hash mismatch: ' + name
    header = (ROOT/'native/rsp/firmware_image.h').read_text()
    array = header.split('firmwareImage[] = {', 1)[1].split('};', 1)[0]
    data = bytes(int(x, 16) for x in re.findall(r'0x([0-9a-fA-F]{2})', array))
    expected = pin['firmware']['common_sha256']
    assert sha(data) == expected and len(data) == pin['firmware']['common_bytes'], 'Embedded firmware mismatch'
    if a.firmware:
        assert a.firmware.read_bytes() == data, 'Rebuilt firmware differs from embedded bytes'
    if a.archive:
        assert sha(a.archive.read_bytes()) == pin['openrsp']['archive_sha256'], 'Release archive mismatch'
    print(f"PASS: {len(pin['vendored_files_sha256'])} pinned source files and {len(data)} firmware bytes")
if __name__ == '__main__': main()
