#!/usr/bin/env python3
"""Run the AIS production pool/route JNI differential on Linux with JDK17."""
import os
from pathlib import Path
import shlex
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
CPP = ROOT / "app/src/main/cpp"
APP = ROOT / "app/src/main/java/dev/carpathian/sdr"
CORE = ROOT / "core/src/main/kotlin/dev/carpathian/sdr/core/decoders"
CACHE = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"


def artifact(group, name, version):
    return next((CACHE / group / name / version).glob("*/*.jar"))


def run(*args):
    args = list(map(str, args))
    print("+", shlex.join(args), flush=True)
    subprocess.run(args, cwd=ROOT, check=True)


def main():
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
    ]
    core = ROOT / "core/build/libs/core.jar"
    if not core.is_file(): raise SystemExit("Build :core:jar first")
    cp = os.pathsep.join([str(core), *map(str, jars)])
    with tempfile.TemporaryDirectory(prefix="zare-ais-pool-") as temp:
        work = Path(temp)
        source = (APP / "Wp1Stream.kt").read_text()
        # Compile the exact native declarations without Android receiver classes.
        declarations = source[source.index("internal object Wp1Native"):source.index("/** Acquisition owns")]
        wp1 = work / "Wp1Native.kt"
        wp1.write_text("package dev.carpathian.sdr\n\n" + declarations)
        run(cxx, "-std=c++17", "-O3", "-pthread", "-shared", "-fPIC", "-ffp-contract=off",
            "-Wall", "-Wextra", "-Werror", "-I" + str(jdk / "include"),
            "-I" + str(jdk / "include/linux"), *(CPP / name for name in (
                "wp1_jni.cpp", "pool_output_wait_jni.cpp", "ais_pool_route_jni.cpp",
                "pool/iq_pool.cpp", "consumers/ais_pool_consumer.cpp",
                "consumers/am_consumer.cpp", "consumers/vfo_consumer.cpp",
                "consumers/spectrum_consumer.cpp")), "-o", work / "libsdr_dsp.so")
        run(cxx, "-std=c++17", "-O3", "-shared", "-fPIC", "-ffp-contract=off",
            "-I" + str(jdk / "include"), "-I" + str(jdk / "include/linux"),
            CPP / "ais_frontend.cpp", "-o", work / "libsdr_ais.so")
        run(java, "-Xmx512m", "-cp", cp, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
            "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", cp,
            "-d", work, *sorted((CORE / "ais").glob("*.kt")), *(CORE / name for name in (
                "IqPacketApi.kt", "PacketApi.kt", "IqTelemetry.kt", "IqPacketHost.kt", "PacketHost.kt")),
            APP / "PoolRoute.kt", APP / "AisPoolRoute.kt", wp1,
            Path(__file__).with_name("AisPoolComparison.kt"))
        run(java, "-Xmx512m", "-Xcheck:jni", "-Djava.library.path=" + temp,
            "-cp", temp + os.pathsep + cp, "dev.carpathian.sdr.AisPoolComparisonKt", *sys.argv[1:])


if __name__ == "__main__":
    main()
