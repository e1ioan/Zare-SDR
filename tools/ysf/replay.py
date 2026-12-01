#!/usr/bin/env python3
"""End-to-end host replay with the existing M17 physical speaker replacement."""
import argparse, os, subprocess, sys
from pathlib import Path
from matrix import iq, waveform, encode

p = argparse.ArgumentParser()
for n in ("fixtures", "host", "work"):
    p.add_argument(n, type=Path)
a = p.parse_args()
w = a.work.resolve()
w.mkdir(parents=True, exist_ok=True)
root = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(root / "tools/rate_matrix"))
from packet_matrix import classpath

jdk = Path(os.environ["JAVA_HOME"])
cp = (
    classpath()
    + os.pathsep
    + str(Path(os.environ["ANDROID_HOME"]) / "platforms/android-36/android.jar")
)


def run(*args):
    subprocess.run(list(map(str, args)), check=True)


frames = (a.fixtures / "frames.bin").read_bytes()
rows = [frames[i : i + 120] for i in range(0, len(frames), 120)]
# The VW case has no terminator and ends on a complete frame (filter tail included).
for name, indexes, fmt in [
    ("dn", range(14), "cu8"),
    ("vw", range(14, 18), "cs16"),
    ("dw", range(19, 24), "cf32"),
    ("cancel", [0, 1, 2], "cu8"),
]:
    selected = [rows[i] for i in indexes]
    (w / (name + ".iq")).write_bytes(
        encode(iq(waveform(selected, 2), 250000, -17000), fmt)
    )
    units = (
        subprocess.check_output([a.host, "bits"], input=b"".join(selected))
        .decode()
        .splitlines()
    )
    (w / (name + ".pcm")).write_bytes(
        b"".join(bytes.fromhex(s.split()[-1]) for s in units)
    )
cpp = root / "app/src/main/cpp"
native = root / "native"
m = native / "vendor/mbelib"
flags = ["-O2", "-ffp-contract=off", "-fPIC", "-ffunction-sections", "-fdata-sections"]
jni = ["-I" + str(jdk / "include"), "-I" + str(jdk / "include/linux")]
run(
    "c++",
    "-std=c++17",
    *flags,
    *jni,
    "-shared",
    "-pthread",
    *[
        cpp / f
        for f in [
            "wp1_jni.cpp",
            "pool_output_wait_jni.cpp",
            "pool/iq_pool.cpp",
            "consumers/am_consumer.cpp",
            "consumers/vfo_consumer.cpp",
            "consumers/spectrum_consumer.cpp",
            "ysf_pool_route_jni.cpp",
        ]
    ],
    native / "ysf/modem.cpp",
    root / "tools/m17/audio_sink.cpp",
    "-o",
    w / "libsdr_dsp.so"
)
objs = []
for n in ["ecc", "mbelib", "ambe3600x2450", "imbe7200x4400"]:
    obj = w / (n + ".o")
    run("cc", *flags, "-c", m / (n + ".c"), "-o", obj)
    objs.append(obj)
# Exercise the full-mode compatibility JNI with the shared recovery helper.
run(
    "c++",
    "-std=c++17",
    *flags,
    *jni,
    "-fvisibility=hidden",
    "-I" + str(m),
    "-I" + str(native / "dmr"),
    "-I" + str(native / "vendor/dsdcc-dmr"),
    "-shared",
    "-Wl,--gc-sections",
    native / "ysf/speech.cpp",
    native / "ysf/speech_jni.cpp",
    native / "ysf/codec.cpp",
    native / "common/ambe_half_rate.cpp",
    *objs,
    "-o",
    w / "libsdr_dmr.so"
)
app = root / "app/src/main/java/dev/carpathian/sdr"
run(
    jdk / "bin/java",
    "-Xmx512m",
    "-cp",
    cp,
    "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
    "-no-stdlib",
    "-no-reflect",
    "-jvm-target",
    "17",
    "-classpath",
    cp,
    "-d",
    w / "classes",
    *[
        app / (s + ".kt")
        for s in [
            "NativeAudio",
            "PoolRoute",
            "Wp1Stream",
            "M17Runtime",
            "YsfRuntime",
            "YsfReader",
            "ReceivedTargetRepository",
        ]
    ],
    Path(__file__).with_name("NoCodecCheck.kt"),
    Path(__file__).with_name("ReplayCheck.kt")
)
run(
    jdk / "bin/java",
    "-Xcheck:jni",
    "-Djava.library.path=" + str(w),
    "-cp",
    str(w / "classes") + os.pathsep + cp,
    "dev.carpathian.sdr.ReplayCheck",
    w,
)

# A fresh JVM with an empty native search path exercises the protocol,
# history and map publication with an absent speech provider.
with (w / "dn.iq").open("rb") as iq:
    rows = subprocess.check_output([a.host, "250000", "-17000", "cu8"], stdin=iq)
empty = w / "no-codec"
empty.mkdir(exist_ok=True)
subprocess.run([str(jdk / "bin/java"), "-Djava.library.path=" + str(empty),
                "-cp", str(w / "classes") + os.pathsep + cp,
                "dev.carpathian.sdr.NoCodecCheck"], input=rows, check=True)
