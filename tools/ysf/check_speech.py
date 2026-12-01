#!/usr/bin/env python3
import argparse, collections, re, subprocess
from pathlib import Path
import numpy as np

p = argparse.ArgumentParser()
for name in ("fixtures", "host", "reference", "mmdvm", "mbelib", "op25"):
    p.add_argument(name, type=Path)
a = p.parse_args()
air = (a.fixtures / "frames.bin").read_bytes()
req = (a.fixtures / "requests.bin").read_bytes()


def run(cmd, data, *args):
    return [
        s.split()
        for s in subprocess.check_output([cmd, *args], input=data).decode().splitlines()
    ]


ours = run(a.host, air, "bits")
dsd = run(a.reference / "reference", air)
assert len(ours) == len(dsd) == 72
vws = bytearray()
for i in range(len(air) // 120):
    f = req[134 * i : 134 * i + 4]
    if f[0] >> 6 == 1 and f[2] & 3 == 3:
        data = air[i * 120 + 30 : (i + 1) * 120]
        vws.extend(data[54:] if f[1] & 63 == 1 else data)
source = (
    (a.mmdvm / "AMBEFEC.cpp")
    .read_text()
    .split("IMBE_INTERLEAVE[] = {")[1]
    .split("}")[0]
)
order = list(map(int, re.findall(r"\d+", source)))
assert sorted(order) == list(range(144))
(a.reference / "air_order.h").write_text(
    "static const int order[]={" + ",".join(map(str, order)) + "};"
)
exe = a.reference / "fullrate"
lib = next(a.op25.rglob("op25_imbe_frame.h")).parent
subprocess.run(
    [
        "c++",
        "-std=c++17",
        "-O2",
        "-I" + str(a.mbelib),
        "-I" + str(lib),
        "-I" + str(a.reference),
        str(Path(__file__).with_name("fullrate_oracle.cpp")),
        *[str(a.reference / (n + ".o")) for n in ("mbelib", "ecc", "imbe7200x4400")],
        "-o",
        str(exe),
    ],
    check=True,
)
op25 = iter(run(exe, bytes(vws)))
stats = collections.defaultdict(list)
dsd_vw = 0
for (dt, b, good, errors, pcm), (other, db, dp) in zip(ours, dsd):
    assert dt == other
    if dt == "3":
        dsd_vw += b == db
        ref, rpcm = next(op25)
    else:
        ref, rpcm = db, dp
    assert b == ref, (dt, b, ref)
    x = np.frombuffer(bytes.fromhex(pcm), "<i2").astype("f8")
    y = np.frombuffer(bytes.fromhex(rpcm), "<i2").astype("f8")
    assert len(x) == len(y) == 160
    stats[dt].append((pcm == rpcm, np.mean((x - y) ** 2), np.mean(y * y)))
assert next(op25, None) is None
for dt, rows in sorted(stats.items()):
    v = np.array(rows)
    rms = (v[:, 1].mean()) ** 0.5
    print(
        "DT",
        dt,
        "units",
        len(v),
        "bits exact",
        len(v),
        "PCM bit-exact",
        int(v[:, 0].sum()),
        "PCM samples",
        160 * len(v),
        "RMS difference (int16)",
        round(rms, 3),
    )
    # Reference DN uses the upstream PRBA low-bit allocation; Zare uses its existing
    # DMR allocation correction. Bound the aggregate 16-bit PCM difference.
    if dt == "3":
        assert v[:, 0].all()
    else:
        assert rms < 256 and v[:, 2].mean() > 0
print(
    "Unmodified DSDcc VW bit matches",
    dsd_vw,
    "of 12. OP25 supplies the full-rate acceptance oracle.",
)
