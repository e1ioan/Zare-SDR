#!/usr/bin/env python3
"""BS sync-center regression. Run run_iq_validation.py first.
Private captures and all derived audio/bitstreams stay in --work, outside source.
Optional --capture-work contains asdriq.cu8 and sigmf/recording.sigmf-data.
"""
import argparse
import csv
import hashlib
import json
from pathlib import Path
import subprocess
import numpy as np

ROOT = Path(__file__).resolve().parents[2]

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--work', required=True, type=Path)
    ap.add_argument('--fixtures', required=True, type=Path)
    ap.add_argument('--build', required=True, type=Path)
    ap.add_argument('--capture-work', type=Path)
    args = ap.parse_args()
    work = args.work.resolve()
    if work.is_relative_to(ROOT):
        raise SystemExit('Output must be outside source')
    work.mkdir(parents=True, exist_ok=True)
    results = []
    rng = np.random.default_rng(7412)
    for name, digest in {
        'aux-periodic': '906a93eb6ccad2aae039326a9860456fad1685fb539b20a8ba2b953bcc355b65',
        'aux-protected': '9327a16eb9840629d06ba52b4e73051c4c841821044b0dd85f0d9d1f56c41c27',
        'aux-orphan': '106a5ca990d664e50931816a0c65a5d8ace0cb03f8607b5166d82e09a03df580',
    }.items():
        assert sha(args.fixtures / (name + '.dis')) == digest, name
    # Independently encoded fixture from run_aux_validation.py. Positive and
    # negative carrier offsets exercise both offset signs, before/after lock.
    for fixture, expected in [('aux-periodic', 431), ('aux-protected', 0), ('aux-orphan', 0)]:
        source = np.fromfile(args.fixtures / (fixture + '.dis'), dtype='<i2').astype(float)
        for hz in [-900, -560, 0, 560, 900]:
            for amplitude, noise in [(1.0, 0), (0.5, 150)]:
                name = f'{fixture}-{hz}-{amplitude}'
                values = source * amplitude + hz * 32768 / 4000
                if noise:
                    values += rng.normal(0, noise, len(values))
                path = work / (name + '.dis')
                np.clip(np.rint(values), -32760, 32760).astype('<i2').tofile(path)
                prefix = work / name
                run = subprocess.run([str(args.build / 'dmr_probe'), str(path), str(prefix), '4096'], check=True, capture_output=True, text=True)
                result = json.loads(run.stdout)
                assert result['output2'] == expected and result['output1'] == 432, (name, result)
                assert result['output_drop'] == 0, (name, result)
                results.append({'case': name, 'offsetHz': hz, 'amplitude': amplitude, 'noiseSigma': noise, 'stats': result})
    captures = []
    if args.capture_work:
        for name, relative, digest, frames, withheld, radio in [
            ('asdriq', 'asdriq.cu8', '94c78c49e02af2c8c121168a7fb657401994e1c2e37d5fa423ad36ae20feb07e', 684, 0, '2683018'),
            ('sigmf', 'sigmf/recording.sigmf-data', '64067c72bccd0c9e723a859edc21dc4bb9a096c524250a94715a9c9a77197857', 738, 9, '2680798')]:
            path = args.capture_work / relative
            assert sha(path) == digest and path.stat().st_size == 30720000
            runs = []
            hashes = []
            for chunk in [4096, 16384]:
                prefix = work / f'{name}-{chunk}'
                run = subprocess.run([str(args.build / 'dmr_iq_probe'), str(path), '1024000', '0', str(prefix), str(chunk), '438475000'], check=True, capture_output=True, text=True)
                stats = json.loads(run.stdout)
                assert stats['emitted'] == frames and stats['withheld'] == withheld, stats
                assert stats['crcFailures'] == stats['signalingFailures'] == stats['outputDrops'] == 0, stats
                assert stats['callStarts'] == 1 and stats['complexSamples'] == 15360000
                rows = list(csv.reader(prefix.with_suffix('.csv').read_text().splitlines()))
                assert len(rows) == frames
                assert all(row[:4] == ['1', radio, '268', '1'] for row in rows)
                assert all(0 <= int(row[4]) < 15360000 and 0 <= int(row[5]) < 3 for row in rows)
                positions = [int(row[4]) * 3 + int(row[5]) for row in rows]
                assert all(a < b for a, b in zip(positions, positions[1:]))
                hashes.append(sha(prefix.with_suffix('.csv')))
                runs.append(stats)
            assert hashes[0] == hashes[1], 'Fragmentation changed PCM/codec/metadata/timing'
            captures.append({'capture': name, 'rawSha256': digest, 'csvSha256': hashes[0], 'runs': runs})
    report = {'syntheticCases': results, 'privateCaptures': captures,
              'limits': 'Host replay only. Capture EOF withholding remains enforced. No RF completeness or phone listening claim.'}
    (work / 'SYNC_CENTER_RESULT.json').write_text(json.dumps(report, indent=2) + '\n')
    print(f'PASS: {len(results)} offset/level/privacy cases; {len(captures)} private captures, two block sizes each')

if __name__ == '__main__':
    main()
