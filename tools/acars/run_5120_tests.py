#!/usr/bin/env python3
"""Pinned 0.40.64 legacy parity and production JNI route validation at 5.120 MS/s."""
import argparse
import hashlib
import os
from pathlib import Path
from zipfile import ZipFile

from make_5120_distinct import make_fixtures
from run_pool_validation import ROOT, HERE, NATIVE, compile_kotlin, independent_oracle, run


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline-zip", type=Path, required=True)
    parser.add_argument("--work", type=Path, required=True)
    args = parser.parse_args()
    assert hashlib.sha256(args.baseline_zip.read_bytes()).hexdigest() == "8d95f3ae509d3be9ed4cd2a07e41c09f098f62d0e4b1d5efe53ba68cd82f402b"
    work = args.work.resolve()
    work.mkdir(parents=True, exist_ok=True)
    with ZipFile(args.baseline_zip) as archive:
        archive.extractall(work / "baseline")
    baseline = work / "baseline/AndroidSDR"
    jdk = Path(os.environ["JAVA_HOME"])
    java = jdk / "bin/java"
    cache = Path.home() / ".gradle/caches/modules-2/files-2.1"
    flags = ["g++", "-std=c++17", "-O3", "-pthread", "-ffp-contract=off", "-Wall", "-Wextra", "-Werror",
             "-shared", "-fPIC", "-I" + str(jdk / "include"), "-I" + str(jdk / "include/linux")]
    for name, root in (("baseline", baseline), ("current", ROOT)):
        libs = work / (name + "-lib")
        libs.mkdir(exist_ok=True)
        run([*flags, root / "app/src/main/cpp/acars_frontend.cpp", "-o", libs / "libsdr_acars.so"],
            work / (name + "-native-build.log"))
        cp = compile_kotlin(java, cache, root / "core/src", work / (name + "-classes"), "AcarsPoolGolden.kt")
        run([java, "-Xmx512m", "-Djava.library.path=" + str(libs), "-cp", cp, "AcarsPoolGoldenKt"],
            work / (name + "-goldens.log"))
    assert (work / "baseline-goldens.log").read_text().splitlines()[1:] == (work / "current-goldens.log").read_text().splitlines()[1:]
    print("PASS exact 0.40.64 CU8 reports and timestamps at 1.024/2.048 MS/s for both presets and six continuity cases", flush=True)
    independent_oracle(work)
    make_fixtures(work, work / "independent-acarsdec")
    app = ROOT / "app/src/main/java/dev/carpathian/sdr"
    wp1 = (app / "Wp1Stream.kt").read_text()
    declarations = work / "Wp1Native.kt"
    declarations.write_text("package dev.carpathian.sdr\n" + wp1[wp1.index("internal object Wp1Native"):wp1.index("/** Acquisition owns")])
    cp = compile_kotlin(java, cache, ROOT / "core/src", work / "route-classes",
                        app / "PoolRoute.kt", app / "AcarsPoolRoute.kt", declarations,
                        HERE / "Acars5120RouteTest.kt")
    libs = work / "current-lib"
    run([*flags, "-I" + str(NATIVE), HERE / "acars_5120_route_jni.cpp",
         *(NATIVE / name for name in ("wp1_jni.cpp", "pool_output_wait_jni.cpp", "pool/iq_pool.cpp",
           "consumers/acars_consumer.cpp", "consumers/am_consumer.cpp", "consumers/vfo_consumer.cpp",
           "consumers/spectrum_consumer.cpp")), "-o", libs / "libsdr_dsp.so"],
        work / "route-native-build.log")
    run([java, "-Xmx768m", "-Xcheck:jni", "-Djava.library.path=" + str(libs), "-cp", cp,
         "dev.carpathian.sdr.Acars5120RouteTestKt", work], work / "route.log")
    print((work / "route.log").read_text(), end="")
    print("PASS production ACARS route validation", flush=True)


if __name__ == "__main__":
    main()
