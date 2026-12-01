"""Compare the original API 1 plugin and M17 decoders with the patched implementation."""

from pathlib import Path
import subprocess
import sys
import tempfile
import os
import ctypes as ct
import random

root = Path(__file__).resolve().parents[2]
baseline = Path(sys.argv[1]).resolve()
jdk = Path(os.environ["JAVA_HOME"])
cmake = os.getenv("CMAKE", "cmake")
ninja = os.getenv("NINJA", "ninja")
with tempfile.TemporaryDirectory() as scratch:
    out = Path(scratch)
    results = []
    for index, project in enumerate([baseline, root]):
        build = out / str(index)
        subprocess.run(
            [
                cmake,
                "-S",
                project / "native/m17",
                "-B",
                build,
                "-G",
                "Ninja",
                "-DCMAKE_MAKE_PROGRAM=" + ninja,
                "-DCMAKE_BUILD_TYPE=Release",
            ],
            check=True,
            stdout=subprocess.DEVNULL,
        )
        subprocess.run(
            [cmake, "--build", build, "-j4"], check=True, stdout=subprocess.DEVNULL
        )
        lib = ct.CDLL(str(build / "libsdr_m17_speech.so"))
        lib.m17_speech_open.argtypes = [ct.c_int]
        lib.m17_speech_open.restype = ct.c_void_p
        lib.m17_speech_decode.argtypes = [ct.c_void_p, ct.c_void_p, ct.c_void_p]
        lib.m17_speech_close.argtypes = [ct.c_void_p]
        rng = random.Random(243)
        pcm = bytearray()
        for mode in (0, 1):
            h = lib.m17_speech_open(mode)
            assert h
            try:
                for _ in range(64):
                    frame = (ct.c_short * 320)()
                    lib.m17_speech_decode(h, rng.randbytes(16), frame)
                    pcm += bytes(frame)
            finally:
                lib.m17_speech_close(h)
        subprocess.run(
            ["bash", project / "tools/voice/run_codec_contract.sh", build], check=True
        )
        subprocess.run(
            [
                jdk / "bin/javac",
                "-cp",
                build,
                "-d",
                build,
                root / "tools/dstar/OldProfiles.java",
            ],
            check=True,
        )
        old = subprocess.check_output(
            [
                jdk / "bin/java",
                "-Djava.library.path=" + str(build),
                "-cp",
                build,
                "dev.carpathian.sdr.voice.OldProfiles",
            ]
        )
        results.append((pcm, old))
    assert results[0] == results[1] and any(results[0][0])
    print(
        "PASS baseline vs patched M17 1600/3200, 128 units and 40960 PCM samples; API 1 profiles 1–3, 192 units and 30720 PCM samples"
    )
