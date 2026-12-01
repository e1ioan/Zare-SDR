#!/usr/bin/env python3
"""Set explicit target widths for the original 97 windows, retaining the recorded source span."""
import argparse
import json
from pathlib import Path


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("out", type=Path)
    for k in ("field", "gold", "perf"):
        p.add_argument(k, type=Path)
    a = p.parse_args()
    a.out.mkdir(parents=True, exist_ok=True)
    for k in ("field", "gold", "perf"):
        rows = json.loads(getattr(a, k).read_text())
        for r in rows:
            name = r["name"]
            if "1090" in name:
                width = 2_000_000
            elif name.startswith(
                ("rs41", "ais-live-capture@161975", "ais-live-capture@162025")
            ):
                width = 25_000
            elif name.startswith("rds-"):
                width = 200_000
            else:
                width = 15_000
            r["selectedWidth"] = min(r["bandwidth"], width)
        (a.out / (k + ".json")).write_text(json.dumps(rows, indent=2) + "\n")


if __name__ == "__main__":
    main()
