#!/usr/bin/env python3
"""Exercise the actual temporary observation and the normal receiver on the same controls."""
import argparse, json, subprocess, sys
from pathlib import Path
from matrix import waveform, iq, encode

p = argparse.ArgumentParser()
for name in ("air", "field", "gold", "fixtures", "host", "signal_build", "out"):
    p.add_argument(name, type=Path)
a = p.parse_args()
a.out.mkdir(exist_ok=True, parents=True)
rows = []
expected = {}
for file in [a.air, a.field, a.gold]:
    for row in json.loads(file.read_text()):
        name = row["name"]
        if (
            file == a.air
            or name in ["noise", "am-speech", "fm-speech"]
            or name.startswith(("m17-", "dmr-", "DMR-test-sigmf@"))
        ):
            rows.append(row)
            expected[name] = (
                "SYNC" if row.get("expected") == "Yaesu System Fusion" else None
            )
raw = (a.fixtures / "frames.bin").read_bytes()
for name, bad in [("ysf-verified-block", False), ("ysf-fich-only", True)]:
    frame = bytearray(raw[:120])
    if bad:
        frame[30:] = bytes(90)
    z = iq(waveform([frame] * 4, 2), 1024000, 22000)
    path = (a.out / (name + ".cu8")).resolve()
    path.write_bytes(encode(z, "cu8"))
    expected[name] = "SYNC" if bad else "CONFIRMED"
    rows.append(
        dict(
            name=name,
            file=str(path),
            dataOffset=0,
            width=2,
            rate=1024000,
            center=433000000,
            target=433022000,
            bandwidth=1024000,
            selectedWidth=12500,
            start=0,
            samples=len(z),
        )
    )
manifest = a.out / "controls.json"
manifest.write_text(json.dumps(rows))
results = a.out / "results.jsonl"
subprocess.run(
    [
        sys.executable,
        str(Path(__file__).resolve().parents[1] / "signal_id/host.py"),
        str(a.signal_build),
        str(manifest),
        str(results),
    ],
    check=True,
    stdout=subprocess.DEVNULL,
)
cards = [json.loads(l) for l in results.read_text().splitlines()]
assert len(cards) == len(rows)
negative = 0
for card, row in zip(cards, rows):
    name = row["name"]
    hits = [x for x in card["card"]["proofs"] if x["decoder"] == "YSF"]
    assert not card.get("error") and [x["strength"] for x in hits] == (
        [expected[name]] if expected[name] else []
    ), (name, hits)
    if name.startswith(("ysf-", "p25", "dstar", "dpmr", "nxdn", "flex")):
        continue
    n = row["width"]
    rate = row["rate"]
    offset = row["target"] - row["center"]
    with Path(row["file"]).open("rb") as f:
        f.seek(row["dataOffset"] + row["start"] * n)
        raw = f.read(row["samples"] * n)
    full = subprocess.check_output(
        [a.host, str(rate), str(offset), {2: "cu8", 4: "cs16", 8: "cf32"}[n]], input=raw
    ).decode()
    assert not any(s.startswith("1 ") for s in full.splitlines()), name
    negative += 1
print(
    f"{len(cards)} Signal ID windows: all YSF judgments exact. {negative} noise, analog, M17 and DMR controls: zero accepted YSF frames, hence zero call, speech and map publications."
)
