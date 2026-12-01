#!/usr/bin/env python3
"""Convert locally obtained Artemis static JSON metadata to Zare catalog v1.

This is a metadata-only interoperability tool, not a downloader. It supports
the documented static/<pageid>/signal.json layout, not the SQLite/media .tar.
Only public civilian/amateur reference categories are included. Unknown fields
or units are not inferred, and no descriptions, recordings or images are copied.
"""

import argparse
import json
import math
from pathlib import Path

LIMIT = 2 * 1024 * 1024
MAX_ENTRIES = 2048
PUBLIC_CATEGORIES = {
    "amateur radio", "broadcast", "broadcasting", "weather",
    "weather satellites", "radiosonde", "radiosondes", "consumer",
    "consumer electronics", "ism", "unlicensed", "meteorological",
}
MODULATIONS = {
    "BFSK": "2FSK", "2-FSK": "2FSK", "4-FSK": "4FSK", "8-FSK": "8FSK",
    "9-FSK": "9FSK", "65-FSK": "65FSK", "BASK": "OOK", "C4FM": "4FSK",
}


def finite_number(value, low, high):
    return (isinstance(value, (int, float)) and not isinstance(value, bool)
            and low <= value <= high and math.isfinite(value))


def values(record, key, low, high):
    rows = record.get(key, [])
    if not isinstance(rows, list):
        return []
    return sorted({r["value"] for r in rows if isinstance(r, dict)
                   and finite_number(r.get("value"), low, high)})


def convert_record(record, pageid):
    cats = record.get("category", [])
    if not isinstance(cats, list) or not all(isinstance(c, str) for c in cats):
        return None
    categories = {c.strip().casefold() for c in cats}
    if not categories & PUBLIC_CATEGORIES or any(
        word in category for category in categories
        for word in ("military", "radar", "tactical", "police", "security")
    ):
        return None
    title = record.get("title")
    if not isinstance(title, str) or not title.strip() or len(title.strip()) > 120:
        return None
    title = title.strip()
    if any(ord(c) < 32 or 127 <= ord(c) <= 159 for c in title):
        return None
    entries = record.get("modulation", [])
    if not isinstance(entries, list):
        entries = []
    modulations = {r["value"].strip().upper() for r in entries if isinstance(r, dict)
                   and isinstance(r.get("value"), str) and 0 < len(r["value"].strip()) <= 30}
    modulations = {MODULATIONS.get(m, m) for m in modulations
                   if all(ord(c) >= 32 and not 127 <= ord(c) <= 159 for c in m)}
    bandwidth = values(record, "bandwidth", .1, 100_000_000)
    frequencies = values(record, "frequency", 1, 100_000_000_000)
    out = {"id": f"artemis-{pageid}", "name": title,
           "reference": f"SigID Wiki page {pageid} (Artemis metadata)"}
    if len(modulations) == 1:
        out["modulation"] = next(iter(modulations))
    if bandwidth:
        out["bandwidthHz"] = [bandwidth[0], bandwidth[-1]]
    if frequencies:
        # No guessing that two nominal frequencies describe a continuous allocation.
        out["frequenciesHz"] = [[f, f] for f in frequencies[:32]]
    return out if "modulation" in out or "bandwidthHz" in out else None


def convert(static, revision):
    if not static.is_dir():
        raise ValueError("Select the extracted Artemis static directory")
    rows = []
    scanned = 0
    for directory in sorted(static.iterdir(), key=lambda p: p.name):
        if (not directory.name.isascii() or not directory.name.isdigit()
                or len(directory.name) > 12 or directory.is_symlink()):
            continue
        file = directory / "signal.json"
        if file.is_symlink() or not file.is_file() or file.stat().st_size > LIMIT:
            continue
        scanned += 1
        if scanned > 10000:
            raise ValueError("Too many source records")
        record = json.loads(file.read_text(encoding="utf-8"))
        if not isinstance(record, dict):
            continue
        row = convert_record(record, directory.name)
        if row:
            rows.append(row)
            if len(rows) > MAX_ENTRIES:
                raise ValueError("Too many output entries")
    if not rows:
        raise ValueError("No compatible civilian/amateur references found")
    return {"format": "zare-signal-catalog", "version": 1,
            "title": "Artemis civilian/amateur metadata", "revision": revision,
            "entries": rows}, scanned


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("static", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--revision", required=True, help="Version of the local source (e.g. Artemis v74)")
    args = parser.parse_args()
    if (not 0 < len(args.revision.strip()) <= 64
            or any(ord(c) < 32 or 127 <= ord(c) <= 159 for c in args.revision.strip())):
        parser.error("Revision must contain 1–64 characters")
    catalog, scanned = convert(args.static, args.revision.strip())
    data = (json.dumps(catalog, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    if len(data) > LIMIT:
        parser.error("Converted database exceeds Zare's 2 MiB limit")
    # Explicitly refuse to overwrite an existing catalog on the desktop.
    with args.output.open("xb") as output:
        output.write(data)
    print(f"Converted {len(catalog['entries'])} of {scanned} records; output {args.output}")
