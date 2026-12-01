#!/usr/bin/env python3
"""Extract the validation excerpts from local MUSAN speech and music parquet shards."""
import argparse
import hashlib
import json
import subprocess
from pathlib import Path

import pyarrow.parquet as parquet


def extract(shard, kind, destination):
    manifest = []
    frames = 0
    for batch in parquet.ParquetFile(shard).iter_batches(batch_size=1):
        row = batch.to_pylist()[0]
        sound = row["audio"]
        recording = next((row[k] for k in ("id", "name", "utt_id") if k in row), sound["path"])
        data = sound["bytes"]
        output = destination / f"{kind}-{len(manifest):03d}.s16"
        subprocess.run(
            ["ffmpeg", "-v", "error", "-i", "pipe:0", "-af", "highpass=f=300,lowpass=f=3000",
             "-ar", "8000", "-ac", "1", "-t", "180", "-f", "s16le", "-y", str(output)],
            input=data, check=True,
        )
        count = output.stat().st_size // 2
        manifest.append([recording, output.name, count, hashlib.sha256(data).hexdigest()])
        frames += count
        if frames >= 8000 * 3600:
            break
    (destination / (kind + ".json")).write_text(json.dumps(manifest, indent=2))
    print(f"{kind}: {len(manifest)} recordings, {frames / 8000:.3f} s")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("speech", type=Path)
    parser.add_argument("music", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    for kind in ("speech", "music"):
        extract(getattr(args, kind), kind, args.output)
