#!/usr/bin/env python3
"""Host-only independent validation of the expanded ISM decoder.

No Android/device, transmit, or third-party runtime dependency. The optional
upstream RF bytes are obtained locally from the exact recorded fixture commit;
they and their resampled derivatives are never included in the source return.
"""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import subprocess
import tempfile

import numpy as np
from scipy.signal import resample_poly

ROOT = Path(__file__).resolve().parents[2]
HERE = ROOT / "tools/ism"
MANIFEST = json.loads((HERE / "weather-expansion-fixtures.json").read_text())


def run(*args, **kwargs):
    return subprocess.run([str(a) for a in args], check=True, **kwargs)


def oracle_rows(oracle, proto, *args, cwd=None):
    r = run(oracle, "-R", proto, *args, "-F", "json", capture_output=True, text=True, cwd=cwd)
    return [json.loads(line) for line in r.stdout.splitlines() if line.startswith("{")]


def expected(row):
    ch = row.get("channel")
    if ch in {"A", "B", "C", "1R", "2F"}:
        ch = {"A": 1, "B": 2, "C": 3, "1R": 1, "2F": 2}[ch]
    def unit(primary, secondary, factor):
        return row.get(primary) if primary in row else (
            row[secondary] * factor if secondary in row else None)
    temp = row.get("temperature_C")
    if "temperature_F" in row:
        temp = (row["temperature_F"] - 32) * 5 / 9
    return [row["model"], row["id"], ch, temp, row.get("humidity"),
            bool(row["battery_ok"]) if "battery_ok" in row else None,
            unit("wind_avg_m_s", "wind_avg_km_h", 1/3.6),
            unit("wind_max_m_s", "wind_max_km_h", 1/3.6),
            row.get("wind_dir_deg"),
            unit("rain_mm", "rain_in", 25.4),
            unit("rain_rate_mm_h", "rain_rate_in_h", 25.4),
            row.get("pressure_hPa")]


def actual(row):
    def number(s):
        return None if s == "null" else float(s)
    return [row[0], int(row[1]), number(row[2]), number(row[3]), number(row[4]),
            None if row[5]=="null" else row[5]=="true", *map(number, row[11:17])]


def matches(a, b):
    return all(math.isclose(x, y, abs_tol=.01, rel_tol=1e-5)
               if isinstance(x, (int, float)) and isinstance(y, (int, float))
               else x == y for x, y in zip(a, b))


def verify(rows, reference):
    assert rows and reference, (rows, reference)
    observed = [actual(row) for row in rows]
    targets = [expected(row) for row in reference]
    # All independent measurement payloads must be represented, no additional
    # identities or fabricated measurements. Repeats are deduplicated by Zare
    # over its existing half-second clock window; compare distinct fields.
    assert all(any(matches(a, b) for b in targets) for a in observed), (observed, targets)
    assert all(any(matches(a, b) for a in observed) for b in targets), (observed, targets)


def write_samples(path, xy, encoding):
    if encoding == "cu8":
        np.rint(xy*127.5+127.5).clip(0,255).astype("u1").tofile(path)
    else:
        np.rint(xy*32768).clip(-32768,32767).astype("<i2").tofile(path)


def wire(hexstr, count):
    return [int(c) for c in "".join(f"{x:08b}" for x in bytes.fromhex(hexstr))[:count]]


def synth(path, rate, encoding, segments):
    # No transmission: generate local baseband samples, at the actual stated
    # input rate, with a small carrier offset and complex DC bias.
    rng = np.random.default_rng(868)
    first = 0
    with path.open("wb") as out:
        for us, high in [(300000, False), *segments, (60000, False)]:
            n = round(rate*us/1e6)
            xy = rng.normal(0,.0002,(n,2))
            xy += [.016,.066]
            if high:
                phase = (np.arange(first, first+n)*2*np.pi*30000/rate)
                xy += .12*np.stack((np.cos(phase),np.sin(phase)),axis=1)
            first += n
            if encoding == "cu8":
                np.rint(xy*127.5+127.5).clip(0,255).astype("u1").tofile(out)
            else:
                np.rint(xy*32768).clip(-32768,32767).astype("<i2").tofile(out)


def pwm(bits, short, long, period, sync, repeats=1):
    data=[]
    for _ in range(repeats):
        data += [(sync,True),(sync,False)]*4
        for v in bits:
            h=long if v else short
            data += [(h,True),(period-h,False)]
    return data


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--jars", required=True, type=Path)
    p.add_argument("--oracle", required=True, type=Path, help="Executable built from project-pinned rtl_433 source")
    p.add_argument("--fixture-repo", required=True, type=Path, help="Local rtl_433_tests Git checkout")
    args=p.parse_args()
    args.oracle=args.oracle.resolve()
    jars=os.pathsep.join(str(j.resolve()) for j in sorted(args.jars.glob("*.jar")))
    assert jars, "Missing compiler/runtime jars"
    with tempfile.TemporaryDirectory(prefix="ism-weather-") as tmp:
        w=Path(tmp)
        cpp=ROOT/"app/src/main/cpp"
        core=ROOT/"core/src/main/kotlin/dev/carpathian/sdr/core"
        d=core/"decoders"
        run("g++","-std=c++17","-O3","-pthread","-ffp-contract=off","-Wall","-Wextra","-Werror",
            "-I"+str(cpp),HERE/"ism_capture_pool.cpp",cpp/"pool/iq_pool.cpp",
            cpp/"consumers/ism_pool_consumer.cpp","-o",w/"replay")
        run("java","-cp",jars,"org.jetbrains.kotlin.cli.jvm.K2JVMCompiler","-jvm-target","17",
            "-no-stdlib","-no-reflect","-classpath",jars,"-d",w/"classes",
            core/"IqRatePlan.kt",core/"ProcessingRates.kt",*[d/n for n in ("PacketApi.kt","IqPacketApi.kt","IqTelemetry.kt")],
            *sorted((d/"ism").glob("*.kt")),HERE/"IsmCapturePool.kt")

        def replay(path,rate,encoding,center,chunk=16384):
            r=run(w/"replay",path,rate,encoding,w/"pulses",chunk,center,capture_output=True,text=True)
            assert "overflow=0 stale=0 rejected=0 skipped=0" in r.stderr,r.stderr
            data=run("java","-cp",str(w/"classes")+os.pathsep+jars,
                     "dev.carpathian.sdr.core.decoders.ism.IsmCapturePoolKt",w/"pulses",rate,center,
                     capture_output=True,text=True).stdout
            return [line.split("\t") for line in data.splitlines()]

        for c in MANIFEST["cases"]:
            b=run("git","-C",args.fixture_repo,"show",MANIFEST["commit"]+":"+c["path"],capture_output=True).stdout
            assert hashlib.sha256(b).hexdigest()==c["sha256"],c["name"]
            original=w/"original.cu8"
            original.write_bytes(b)
            # rtl_433 recognizes tuning/rate tokens in filenames. Do not let a
            # random temporary-directory name supply unintended metadata.
            reference=oracle_rows(args.oracle,c["oracleProtocol"],"-s",c["rate"],"-r",original.name,cwd=w)
            xy=(np.frombuffer(b,np.uint8).reshape(-1,2).astype(float)-127.5)/127.5
            rate=1024000
            factor=math.gcd(rate,c["rate"])
            resampled=resample_poly(xy,rate//factor,c["rate"]//factor,axis=0)
            path=w/"capture.cu8"
            write_samples(path,resampled,"cu8")
            rows=replay(path,rate,"cu8",c["centerHz"])
            if "negative" in c:
                assert not rows,(c["name"],rows)
                if c["name"]=="acurite986neg":
                    assert reference,"Missing oracle partial-frame control"
                else:
                    assert not reference,(c,reference)
                print("PASS negative",c["name"],c["negative"],flush=True)
                continue
            verify(rows,reference)
            print("PASS recorded",c["name"],"center",c["centerHz"],"reports",len(rows),
                  json.dumps([actual(row) for row in rows]),flush=True)
            if c["name"] in {"wh1050-868","gt02","tx141w","oregon-thgr"}:
                assert replay(path,rate,"cu8",c["centerHz"],257)==rows,c["name"]
                print("PASS split invariant",c["name"],flush=True)
            if c["name"] in {"wh1050-868","gt02","wh1080"}:
                for rate,enc in [(2048000,"cu8"),(2000000,"cs16")]:
                    factor=math.gcd(rate,c["rate"])
                    resampled=resample_poly(xy,rate//factor,c["rate"]//factor,axis=0)
                    path=w/("capture."+enc)
                    write_samples(path,resampled,enc)
                    data=replay(path,rate,enc,c["centerHz"])
                    verify(data,reference)
                    assert replay(path,rate,enc,c["centerHz"],257)==data
                    print("PASS additional format/rate",c["name"],enc,rate,flush=True)

        # Published TX141TH valid row, and locally generated full negative 986
        # data. Verify the independent wire oracle first; then actual IQ replay.
        th="E7112C0A9E00"
        thref=oracle_rows(args.oracle,73,"-y","{41}18eed3f56180")
        fridge="A1083540C7"
        fref=oracle_rows(args.oracle,41,"-y","{40}"+fridge)
        fridge_pulses=[(1600,True),(1600,False)]*4
        for bit in wire(fridge,40):
            fridge_pulses += [(200,True),(880 if bit else 520,False)]
        fridge_pulses += [(200,True)]
        for name,segments,ref in [("TX141TH",pwm(wire(th,41),208,417,625,833),thref),
                                  ("986-negative",fridge_pulses,fref)]:
            for rate,enc,center in [(1024000,"cu8",433920000),(2000000,"cs16",868300000)]:
                path=w/("synth."+enc)
                synth(path,rate,enc,segments)
                data=replay(path,rate,enc,center)
                verify(data,ref)
                assert replay(path,rate,enc,center,257)==data
                print("PASS synthetic",name,enc,rate,center,flush=True)

        for center in (433920000,868300000):
            path=w/"noise.cu8"
            rng=np.random.default_rng(1024)
            write_samples(path,rng.normal(0,.01,(1024000,2)),"cu8")
            assert not replay(path,1024000,"cu8",center)
        print("PASS two-band noise rejection",flush=True)


if __name__=="__main__":
    main()
