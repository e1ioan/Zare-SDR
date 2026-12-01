"""Inspect the merged release ELF libraries and minimized DEX without packaging an APK."""

import re
import subprocess
from pathlib import Path


def readelf(path, option):
    return subprocess.check_output(["readelf", "--wide", option, path], text=True)


build = Path("app/build/intermediates")
for flavor in ("full", "play"):
    variant = f"{flavor}Release"
    task = variant[0].upper() + variant[1:]
    dex_files = sorted((build / "dex" / variant / f"minify{task}WithR8").glob("*.dex"))
    dex = b"".join(file.read_bytes() for file in dex_files)
    for descriptor in (
        b"Ldev/carpathian/sdr/M17CryptoNative;",
        b"Ldev/carpathian/sdr/M17Speech;",
    ):
        assert descriptor in dex, (variant, descriptor)
    for abi in ("arm64-v8a", "x86_64"):
        libs = (
            build
            / "merged_native_libs"
            / variant
            / f"merge{task}NativeLibs"
            / "out/lib"
            / abi
        )
        speech = libs / "libsdr_m17_speech.so"
        symbols = readelf(speech, "--dyn-syms")
        for entry in (
            "Java_dev_carpathian_sdr_M17CryptoNative_openPayload",
            "Java_dev_carpathian_sdr_M17Speech_open",
            "Java_dev_carpathian_sdr_M17Speech_decode",
            "Java_dev_carpathian_sdr_M17Speech_close",
        ):
            assert entry in symbols, (speech, entry)
        assert not re.search(r"(?i)dmr|mbe_", symbols)
        needed = set(
            re.findall(r"Shared library: \[(.*?)\]", readelf(speech, "--dynamic"))
        )
        assert "libc.so" in needed and needed <= {"libc.so", "libm.so", "libdl.so"}, (
            needed
        )
        align = [
            int(line.split()[-1], 0)
            for line in readelf(speech, "--program-headers").splitlines()
            if line.lstrip().startswith("LOAD ")
        ]
        assert align and min(align) >= 16384
        dmr = readelf(libs / "libsdr_dmr.so", "--dyn-syms")
        for entry in (
            "NativeDmr_readData",
            "NativeDmr_readSpeech",
            "YsfRecovery_read",
            "zare_aes256_block",
            "applyMotorolaBasicPrivacy",
            "arc4Keystream",
        ):
            assert entry in dmr, (variant, abi, entry)
        for entry in (
            "DstarFullSpeech_decode",
            "mbe_processAmbe2450Dataf",
            "mbe_processAmbe2400Data",
        ):
            assert (entry in dmr) == (flavor == "full"), (variant, abi, entry)
        assert "DstarPoolNative_read" in readelf(libs / "libsdr_dsp.so", "--dyn-syms")
        print(
            f"PASS {variant} {abi}: R8 JNI classes, native bindings, independent M17 and 16 KiB ELF alignment"
        )

for abi in ("arm64-v8a", "x86_64"):
    plugin = (
        Path("voice-plugin/build/intermediates/merged_native_libs")
        / "release/mergeReleaseNativeLibs/out/lib"
        / abi
    )
    libs = list(plugin.glob("*.so"))
    assert [f.name for f in libs] == ["libzare_voice.so"], libs
    symbols = readelf(libs[0], "--dyn-syms")
    assert "CodecNative_process" in symbols and "mbe_processAmbe2400Data" in symbols
    assert not re.search(
        r"(?i)M17Crypto|m17_open_payload|m17_speech|arc4Keystream|zare_aes", symbols
    )
    print(
        f"PASS Voice plugin {abi}: codec only, M17 and key handling stay in the receiver"
    )
