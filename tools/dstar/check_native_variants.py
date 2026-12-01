"""Check build.ninja and dynamic symbols of six NDK CMake build directories."""

import argparse
from pathlib import Path
import subprocess

p = argparse.ArgumentParser(description=__doc__)
for flavor in ("full", "play", "voice"):
    p.add_argument(
        "--" + flavor, nargs=2, required=True, type=Path, metavar=("ARM64", "X86_64")
    )
args = p.parse_args()
for flavor, dirs in vars(args).items():
    for abi, directory in zip(("arm64-v8a", "x86_64"), dirs):
        graph = (directory / "build.ninja").read_text()

        def elf(path, option):
            return subprocess.check_output(
                ["readelf", "--wide", option, str(path)], text=True
            )

        path = directory / (
            "libzare_voice.so" if flavor == "voice" else "libsdr_dmr.so"
        )
        symbols = elf(path, "--dyn-syms")
        assert ("AArch64" if abi == "arm64-v8a" else "X86-64") in elf(
            path, "--file-header"
        )
        assert ("mbe_processAmbe2400Data" in symbols) == (flavor != "play")
        assert ("ambe3600x2400.c.o" in graph) == (flavor != "play")
        assert ("dstar/codec.cpp.o" in graph) == (flavor != "play")
        if flavor == "voice":
            assert (
                "CodecNative_process" in symbols
                and "dstar_pool_route_jni.cpp" not in graph
            )
            assert "/tiny-aes/" not in graph and "dmr_engine.cpp.o" not in graph
        else:
            assert "DstarPoolNative_read" in elf(
                directory / "libsdr_dsp.so", "--dyn-syms"
            )
            assert ("DstarFullSpeech_decode" in symbols) == (flavor == "full")
            assert "m17_speech_decode" in elf(
                next(directory.rglob("libsdr_m17_speech.so")), "--dyn-syms"
            )
            if flavor == "play":
                assert "mbelib.c.o" not in graph
        print("PASS", flavor, abi)
