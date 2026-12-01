#!/usr/bin/env python3
"""Run the ADS-B pool/route JNI fixture and precision checks on Linux with JDK17."""
import argparse
import os
from pathlib import Path
import shlex
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]
CPP = ROOT / "app/src/main/cpp"
APP = ROOT / "app/src/main/java/dev/carpathian/sdr"
CACHE = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"


def artifact(group, name, version):
    return next((CACHE / group / name / version).glob("*/*.jar"))


def run(*args):
    args = list(map(str, args))
    print("+", shlex.join(args), flush=True)
    subprocess.run(args, cwd=ROOT, check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--wide", action="store_true", help="generated wide IQ, boundaries, capture and paced run")
    group.add_argument("--replay", type=Path, nargs="+", help="operator SigMF files at their recorded rate")
    args = parser.parse_args()
    jdk = Path(os.environ["JAVA_HOME"])
    java = jdk / "bin/java"
    cxx = os.environ.get("CXX", "g++")
    kotlin = "org.jetbrains.kotlin"
    jars = [
        *(artifact(kotlin, name, "2.1.20") for name in (
            "kotlin-compiler-embeddable", "kotlin-stdlib", "kotlin-script-runtime")),
        artifact(kotlin, "kotlin-reflect", "1.6.10"),
        artifact("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"),
        artifact("org.jetbrains", "annotations", "13.0"),
        artifact("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.8.0"),
        artifact("com.google.code.gson", "gson", "2.13.1"),
    ]
    cp = os.pathsep.join(map(str, jars))
    with tempfile.TemporaryDirectory(prefix="zare-adsb-pool-") as temp:
        work = Path(temp)
        source = (APP / "Wp1Stream.kt").read_text()
        # Compile the exact native declarations without Android receiver classes.
        declarations = source[source.index("internal object Wp1Native"):source.index("/** Acquisition owns")]
        wp1 = work / "Wp1Native.kt"
        wp1.write_text("package dev.carpathian.sdr\n\n" + declarations)
        run(cxx, "-std=c++17", "-O3", "-pthread", "-shared", "-fPIC", "-ffp-contract=off",
            "-Wall", "-Wextra", "-Werror", "-I" + str(jdk / "include"),
            "-I" + str(jdk / "include/linux"), *(CPP / name for name in (
                "wp1_jni.cpp", "pool_output_wait_jni.cpp", "adsb_pool_route_jni.cpp",
                "pool/iq_pool.cpp", "consumers/adsb_pool_consumer.cpp",
                "consumers/am_consumer.cpp", "consumers/vfo_consumer.cpp",
                "consumers/spectrum_consumer.cpp")), Path(__file__).with_name("adsb_cf32_host_jni.cpp"),
            "-o", work / "libsdr_dsp.so")
        run(cxx, "-std=c++17", "-O3", "-pthread", "-shared", "-fPIC", "-ffp-contract=off",
            "-Wall", "-Wextra", "-Werror", "-I" + str(jdk / "include"),
            "-I" + str(jdk / "include/linux"), CPP / "adsb_frontend.cpp",
            "-o", work / "libsdr_adsb.so")
        core = ROOT / "core/build/libs/core.jar"
        if not core.is_file():
            raise SystemExit("Build :core:jar first")
        cp = str(core) + os.pathsep + cp
        phone = work / "phone.zip"
        run(sys.executable, ROOT / "tools/adsb/make_phone_clip.py", phone)
        with zipfile.ZipFile(phone) as archive:
            clip = work / "phone.iq"
            clip.write_bytes(archive.read("ADS-B-synthetic-1090MHz.iq"))
        run(java, "-Xmx512m", "-cp", cp, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
            "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", cp,
            "-d", work, APP / "PoolRoute.kt", APP / "AdsbPoolRoute.kt",
            APP / "ReceivedTargetRepository.kt", wp1, Path(__file__).with_name("AdsbPoolGoldens.kt"),
            Path(__file__).with_name("AdsbSynthetic.kt"), Path(__file__).with_name("AdsbInterpolationPool.kt"),
            Path(__file__).with_name("AdsbWidePool.kt"))
        vm = [java, "-Xmx512m", "-Xcheck:jni", "-Djava.library.path=" + temp, "-cp", temp + os.pathsep + cp]
        if args.wide:
            scenes = work / "scenes"
            run(sys.executable, Path(__file__).with_name("make_wide_scenes.py"), scenes)
            run(*vm, "dev.carpathian.sdr.AdsbWidePoolKt", "scenes", scenes)
        elif args.replay:
            run(*vm, "dev.carpathian.sdr.AdsbWidePoolKt", "replay", *(p.resolve() for p in args.replay))
        else:
            run(*vm, "dev.carpathian.sdr.AdsbPoolGoldensKt", clip)


if __name__ == "__main__":
    main()
