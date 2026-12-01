#!/usr/bin/env python3
"""Export the completed Horus suite's final v2 modulation as portable SigMF.

Synthetic telemetry only: payload 513 near Adelaide; 434 MHz is test metadata.
The source waveform includes three CRC-valid reports and one deliberately bad CRC.
"""
import argparse
import io
import json
import tarfile
from pathlib import Path

import numpy as np
from scipy.signal import resample_poly

parser = argparse.ArgumentParser()
parser.add_argument('--work', type=Path, required=True)
parser.add_argument('--output', type=Path, required=True)
args = parser.parse_args()
results = json.loads((args.work / 'results.json').read_text())
assert len(results) == 8 and results[-1]['version'] == 2, 'Complete run_horus_tests.py first'
assert args.output.suffix == '.sigmf', 'Use uncompressed .sigmf USTAR, not ZIP'
low = np.fromfile(args.work / 'mod.cf32', dtype=np.complex64)
assert len(low) > 0 and np.isfinite(low).all()
# Reference modulator uses 48 kS/s complex IQ centered at Fs/4.
low *= np.exp(-2j * np.pi * .25 * np.arange(len(low)))
iq = resample_poly(low, 64, 3).astype(np.complex64)  # declared 1.024 MS/s
x = np.clip(iq.view(np.float32) * .2, -.99, .99) * 32768
data = np.where(x >= 0, np.floor(x + .5), np.ceil(x - .5)).astype('<i2').tobytes()
meta = {
    'global': {
        'core:datatype': 'ci16_le', 'core:sample_rate': 1024000, 'core:version': '1.0.0',
        'core:recorder': 'Zare pinned upstream Horus test',
        'core:description': 'Synthetic Horus v2: payload 513, 3 valid reports and 1 CRC-invalid frame. Select Horus v1/v2 before replay. Test positions near Adelaide.',
    },
    'captures': [{'core:sample_start': 0, 'core:frequency': 434000000}],
    'annotations': [],
}
args.output.parent.mkdir(parents=True, exist_ok=True)
with tarfile.open(args.output, 'w', format=tarfile.USTAR_FORMAT) as archive:
    for name, contents in [('horus-v2.sigmf-meta', json.dumps(meta, indent=2).encode()),
                           ('horus-v2.sigmf-data', data)]:
        member = tarfile.TarInfo(name)
        member.size = len(contents)
        archive.addfile(member, io.BytesIO(contents))
print(args.output.resolve(), len(iq), 'complex samples at 1.024 MS/s; synthetic CS16')
