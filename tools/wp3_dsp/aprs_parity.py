#!/usr/bin/env python3
"""Compare the pristine CU8 tap and pooled CF32 tap on the Dire Wolf fixture."""
from pathlib import Path
import hashlib
import os
import subprocess
import sys
import tempfile
import wave

import numpy as np

root = Path(__file__).resolve().parents[2]
tool = Path(__file__).resolve().parent
src = root / "app/src/main/cpp"
fixtures = root / "core/src/test/resources/decoders/aprs"
reference = Path(sys.argv[1]).resolve()
cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"

def cached(group, artifact, version):
    paths = list((cache / group / artifact / version).glob("*/*.jar"))
    if len(paths) != 1:
        raise SystemExit(f"Missing {group}:{artifact}:{version}; set WP3_KOTLIN_CP")
    return str(paths[0])

def run(*args):
    print("+", *args, flush=True)
    subprocess.run(args, check=True)

cp = os.environ.get("WP3_KOTLIN_CP") or os.pathsep.join(
    cached(*dep) for dep in (
        ("org.jetbrains.kotlin", "kotlin-compiler-embeddable", "2.1.20"),
        ("org.jetbrains.kotlin", "kotlin-stdlib", "2.1.20"),
        ("org.jetbrains.kotlin", "kotlin-script-runtime", "2.1.20"),
        ("org.jetbrains.kotlin", "kotlin-reflect", "1.6.10"),
        ("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"),
        ("org.jetbrains", "annotations", "13.0"),
        ("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.8.0"),
    )
)
java = str(Path(os.environ.get("JAVA_HOME", "/usr")) / "bin/java")
core = root / "core/src/main/kotlin/dev/carpathian/sdr/core/decoders"
sources = [core / "PacketApi.kt", *sorted((core / "ax25").glob("*.kt")),
           *(core / "aprs" / name for name in ("AprsEngine.kt", "AprsReport.kt")),
           tool / "AprsParity.kt"]

with tempfile.TemporaryDirectory(prefix="zare-wp3-aprs-") as work:
    work = Path(work)
    run("g++", "-std=c++17", "-O2", f"-I{reference}", root / "tools/aprs/nfm_tap.cpp", "-o", work / "legacy")
    run("g++", "-std=c++17", "-O2", "-pthread", f"-I{src}", tool / "pooled_nfm_tap.cpp",
        src / "pool/iq_pool.cpp", src / "consumers/vfo_consumer.cpp", "-o", work / "pooled")
    run(java, "-cp", cp, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
        "-jvm-target", "17", "-classpath", cp, "-d", work / "classes", *sources)
    with wave.open(str(fixtures / "direwolf-64000.wav"), "rb") as wav:
        assert (wav.getframerate(), wav.getnchannels(), wav.getsampwidth()) == (64000, 1, 2)
        audio = np.frombuffer(wav.readframes(wav.getnframes()), dtype="<i2").astype(np.float64) / 32768
    for rate in (1024000, 2048000):
        count = len(audio) * (rate // 64000)
        up = np.interp(np.arange(count) * 64000 / rate, np.arange(len(audio)), audio)
        phase = np.cumsum(up) * (2 * np.pi * 2500 / rate)
        iq = np.empty(count * 2, dtype=np.uint8)
        iq[0::2] = np.rint(127.5 + 80 * np.cos(phase)).astype(np.uint8)
        iq[1::2] = np.rint(127.5 + 80 * np.sin(phase)).astype(np.uint8)
        iq.tofile(work / "input.cu8")
        for path in ("legacy", "pooled"):
            run(work / path, str(rate), work / "input.cu8", work / f"{path}.f32")
        raw = (work / "pooled.f32").read_bytes()
        assert len(raw) == len(audio) * 4 and raw == (work / "legacy.f32").read_bytes()
        print(f"APRS raw rate={rate} pcm={len(audio)} bit_exact=1 sha256={hashlib.sha256(raw).hexdigest()}", flush=True)
        run(java, "-cp", str(work / "classes") + os.pathsep + cp, "AprsParityKt",
            fixtures / "expected-wire.hex", work / "legacy.f32", work / "pooled.f32", str(rate))
