#!/usr/bin/env python3
"""Private SDRangel 125k IQ inspection through an alternate offline frontend.

This is NOT the Android IQ frontend, an SDRangel importer, or packet repair.
Uses complete original IQ; never fills absent data using text or checksums.
Generated discriminator and recovered bytes must remain outside published source.
Requires NumPy/SciPy and the host dmr_data_dis_burst_probe target.
"""
import argparse
import binascii
import csv
import hashlib
import json
import struct
import subprocess
import zlib
from pathlib import Path

import numpy as np
from scipy.signal import fftconvolve, firwin, resample_poly

ROOT = Path(__file__).resolve().parents[2]
p = argparse.ArgumentParser(description=__doc__)
p.add_argument('recording', type=Path)
p.add_argument('--build', type=Path, required=True)
p.add_argument('--work', type=Path, required=True)
p.add_argument('--channel-offset-hz', type=float, required=True)
a = p.parse_args()
w = a.work.resolve()
assert not w.is_relative_to(ROOT)
assert 32 < a.recording.stat().st_size <= 32 + 125000 * 60 * 8
b = a.recording.read_bytes()
rate, center, utc, bits, filler, crc = struct.unpack('<IQQIII', b[:32])
assert rate == 125000 and bits in [16, 24] and filler == 0
assert zlib.crc32(b[:28]) == crc and abs(a.channel_offset_hz) < 50000
sample_bytes = 4 if bits == 16 else 8
assert (len(b)-32) % sample_bytes == 0
x = np.frombuffer(b[32:], '<i2' if bits == 16 else '<i4').reshape(-1, 2)
x = x.astype(np.float64) / (1 << (bits-1))
assert len(x) <= rate*60
w.mkdir(parents=True, exist_ok=True)
z = (x[:, 0]+1j*x[:, 1])*np.exp(-2j*np.pi*a.channel_offset_hz*np.arange(len(x))/rate)
z = fftconvolve(z, firwin(257, 6500, fs=rate, window='blackman'), mode='same')
fm = np.angle(z[1:]*z[:-1].conj())*rate/(2*np.pi)
pcm = resample_poly(fm, 48, 125)
dis = w/'private-discriminator.s16'
dis.write_bytes(np.clip(pcm*32768/4000, -32760, 32760).astype('<i2').tobytes())
bursts = w/'private-bursts.csv'
result = subprocess.run([str((a.build/'dmr_data_dis_burst_probe').resolve()),
                         str(dis), str(bursts)], check=True, capture_output=True, text=True)
stats = json.loads(result.stdout)
rows = list(csv.reader(bursts.open()))
headers = []
for i, r in enumerate(rows):
    if r[4:6] != ['6', '1']:
        continue
    h = bytes.fromhex(r[6])
    if int.from_bytes(h[10:], 'big') != binascii.crc_hqx(h[:10], 0)^0xffff^0xcccc:
        continue
    dpf, sap = h[0] & 15, h[1] >> 4
    # Only DPF2 has the unconfirmed count/cadence used by these measurements.
    if dpf != 2:
        continue
    at = int(r[0])/48000
    blocks = h[8] & 127
    following = []
    for q in rows[i+1:]:
        if int(q[0])-int(r[0]) > 48000 or q[4] == '6':
            break
        if q[1:5] == [r[1], r[2], r[3], '7']:
            following.append(q)
    end = at + blocks*.06
    start, stop = max(0, int((end-.025)*rate)), min(len(x), int((end-.002)*rate))
    rms = float(np.sqrt(np.mean(x[start:stop]**2))) if stop > start else None
    headers.append(dict(timeSeconds=at, source=int.from_bytes(h[5:8], 'big'),
                        destination=int.from_bytes(h[2:5], 'big'), group=bool(h[0]&128),
                        color=int(r[3]), dpf=dpf, sap=sap, declaredBlocks=blocks,
                        observedRateHalfBlocks=len(following),
                        fecAcceptedBlocks=sum(q[5] == '1' for q in following),
                        expectedLastBurstRmsFullScale=rms))
n = len(x)//125
energy = np.sqrt(np.mean(x[:n*125].reshape(n, 125, 2)**2, axis=(1, 2)))
indices = np.flatnonzero(energy > .05)
intervals = [[int(r[0])/1000, (int(r[-1])+1)/1000]
             for r in np.split(indices, np.flatnonzero(np.diff(indices)>1)+1) if len(r)>1]
report = dict(scope='Actual RF, alternate offline frontend, host only; no accepted inferred text.',
              recordingSha256=hashlib.sha256(b).hexdigest(), rate=rate, centerHz=center,
              sampleBits=bits, durationSeconds=len(x)/rate, utcMillis=utc,
              channelOffsetHz=a.channel_offset_hz, headers=headers, decoder=stats,
              rfIntervalsAbove005FullScale=intervals,
              method='Float64 IQ, Blackman FIR257 6500Hz same-convolution, phase FM, resample_poly 48/125; source times approximate to one discriminator sample. No burst normalization, synthesis, or integrity bypass.')
(w/'CAPTURE_RESULT.json').write_text(json.dumps(report, indent=2)+'\n')
print(json.dumps(report, indent=2))
