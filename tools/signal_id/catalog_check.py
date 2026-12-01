#!/usr/bin/env python3
"""Verify every reported identity and write an auditable duration and evidence table."""
import argparse
import csv
import json
from pathlib import Path

SYNC_FAMILIES = {"P25", "NXDN", "DPMR", "DSTAR", "YSF", "FLEX", "SSTV"}


def read(path):
    return [json.loads(s) for s in path.read_text().splitlines()]


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument(
        "--groups",
        nargs="+",
        type=Path,
        required=True,
        help="Directories with catalog.json and final.jsonl",
    )
    p.add_argument("--regression", type=Path, required=True)
    p.add_argument(
        "--old",
        type=Path,
        required=True,
        help="227 result directory (actual-field/gold/perf.jsonl)",
    )
    p.add_argument("--out", type=Path, required=True)
    a = p.parse_args()
    a.out.mkdir(parents=True, exist_ok=True)
    table = []

    def add(group, row, expected, w):
        c = row["card"]
        assert not row["error"] and c and c["drops"] == 0, w["name"]
        proof = c["proofs"]
        assert all(
            c["first"] <= x["firstSample"] <= x["lastSample"] <= c["through"]
            for x in proof
        ), (w["name"], proof)
        actual = sorted((x["name"], x["strength"]) for x in proof)
        assert expected == actual, (w["name"], expected, actual)
        assert (
            c["measured"] <= 5 * w["rate"]
            and c["through"] - c["first"] == c["measured"]
        )
        value = " | ".join(x[0] + " / " + x[1] for x in expected) or "Features"
        table.append(
            dict(
                group=group,
                window=w["name"],
                rate=w["rate"],
                target=w["target"],
                selectedWidth=c["plan"]["selectedWidth"],
                start=c["first"],
                through=c["through"],
                seconds=c["measured"] / w["rate"],
                expected=value,
                actual=value,
                counts=",".join(str(x["count"]) for x in proof),
                gapResets=c["gaps"],
                skipped=c["drops"],
            )
        )

    for k in ["field", "gold", "perf"]:
        old = read(a.old / ("actual-" + k + ".jsonl"))
        new = read(a.regression / (k + ".jsonl"))
        windows = json.loads((a.regression / (k + ".json")).read_text())
        assert len(old) == len(new) == len(windows)
        for before, after, w in zip(old, new, windows):
            assert before["window"] == w["name"] == after["window"]
            add(
                "227-" + k,
                after,
                sorted((z["name"], z["strength"]) for z in before["card"]["proofs"]),
                w,
            )
    for group in a.groups:
        rows = read(group / "final.jsonl")
        windows = json.loads((group / "catalog.json").read_text())
        assert [r["window"] for r in rows] == [w["name"] for w in windows]
        for row, w in zip(rows, windows):
            label = w["expected"]
            sync = label and (
                label.startswith(
                    ("P25", "NXDN", "dPMR", "D-STAR", "Yaesu", "FLEX", "SSTV")
                )
            )
            req = [(label, "SYNC" if sync else "CONFIRMED")] if label else []
            add(group.name, row, req, w)
            if row["window"] == "p25-split-across-gap":
                assert row["card"]["gaps"] == 1
            if sync and not label.startswith("SSTV"):
                assert row["card"]["proofs"][0]["count"] >= 2
    with (a.out / "evidence.tsv").open("w") as out:
        writer = csv.DictWriter(out, fieldnames=list(table[0]), dialect="excel-tab")
        writer.writeheader()
        writer.writerows(table)
    assert len({r["window"] for r in table}) == len(table)
    for group in sorted({r["group"] for r in table}) + ["total"]:
        rows = [r for r in table if group == "total" or r["group"] == group]
        negative = [r for r in rows if r["expected"] == "Features"]
        print(
            f'{group}: {len(rows)} windows / {sum(r["seconds"] for r in rows):.3f} s; '
            f'{len(negative)} expected feature-only windows / {sum(r["seconds"] for r in negative):.3f} s; '
            f"zero false proofs, zero skips"
        )


if __name__ == "__main__":
    main()
