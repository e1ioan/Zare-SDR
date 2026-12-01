#!/usr/bin/env python3
"""Make portable, centered SigMF examples from the independently checked positive windows."""
import argparse
import hashlib
import io
import json
import tarfile
from pathlib import Path
import numpy as np
from catalog_fixtures import Corpus


def record(path, meta, data):
    stem = path.stem
    with tarfile.open(path, "w", format=tarfile.USTAR_FORMAT) as bundle:
        for ext, payload in [
            ("sigmf-meta", json.dumps(meta, indent=2).encode()),
            ("sigmf-data", data),
        ]:
            member = tarfile.TarInfo(stem + "." + ext)
            member.mtime = 0
            member.size = len(payload)
            bundle.addfile(member, io.BytesIO(payload))


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("work", type=Path)
    p.add_argument("out", type=Path)
    p.add_argument("groups", nargs="+", type=Path)
    a = p.parse_args()
    a.out.mkdir(exist_ok=True, parents=True)
    c = Corpus(a.work)
    table = []
    for group in a.groups:
        rows = json.loads((group / "catalog.json").read_text())
        for r in rows:
            n = r["name"]
            label = r["expected"]
            if not label or not (n.endswith("-clean") or n == "wenet-v2-image"):
                continue
            rate = r["rate"]
            delta = r["target"] - r["center"]
            with open(r["file"], "rb") as f:
                f.seek(r["dataOffset"] + r["start"] * 2)
                raw = np.frombuffer(f.read(r["samples"] * 2), dtype="u1").reshape(-1, 2)
            z = (
                raw[:, 0].astype(np.float32)
                - 127.5
                + 1j * (raw[:, 1].astype(np.float32) - 127.5)
            ) / 127.5
            if delta:
                z *= np.exp(-2j * np.pi * (delta / rate) * np.arange(len(z)))
            # Short seeds repeat complete independent transmissions. Keep the body small
            # enough to replay again after inspection. Robot 36 is the long Open decoder case.
            if n == "sstv-Robot36-clean":
                z = z[: round(2.4 * rate)]
                z = np.tile(z, 9)
            elif len(z) / rate < 2.12:
                z = np.tile(z, int(np.ceil(2.12 * rate / len(z))))
            name = n.removesuffix("-clean")
            iq = c.write(name, z)
            data = iq.read_bytes()
            meta = {
                "global": {
                    "core:datatype": "cu8",
                    "core:sample_rate": rate,
                    "core:version": "1.0.0",
                    "core:description": "Signal ID test. "
                    + label
                    + ". Select "
                    + str(r["selectedWidth"])
                    + " Hz.",
                    "core:recorder": "Zare Signal ID independent test corpus",
                },
                "captures": [{"core:sample_start": 0, "core:frequency": r["target"]}],
                "annotations": [],
            }
            dest = a.out / (name + ".sigmf")
            record(dest, meta, data)
            c.window(
                "phone-" + name,
                iq,
                rate,
                r["target"],
                r["target"],
                r["selectedWidth"],
                label,
            )
            if n == "sstv-Robot36-clean":
                c.window(
                    "phone-Robot36-later",
                    iq,
                    rate,
                    r["target"],
                    r["target"],
                    r["selectedWidth"],
                    label,
                    start=7.3,
                )
            table.append(
                dict(
                    file=dest.name,
                    mode=label,
                    rate=rate,
                    centerHz=r["target"],
                    widthHz=r["selectedWidth"],
                    seconds=len(data) / 2 / rate,
                    sourceWindow=n,
                    dataSHA256=hashlib.sha256(data).hexdigest(),
                    archiveSHA256=hashlib.sha256(dest.read_bytes()).hexdigest(),
                )
            )
    c.finish()
    (a.out / "index.json").write_text(json.dumps(table, indent=2) + "\n")


if __name__ == "__main__":
    main()
