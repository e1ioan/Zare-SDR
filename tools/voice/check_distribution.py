"""Check receiver distributions, plugin, and production native compile inputs."""
import argparse
import json
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]
ABIS = ("arm64-v8a", "x86_64")


def elf(path, flag):
    return subprocess.check_output(["readelf", "--wide", flag, path], text=True)


def sources(module, variant):
    for abi in ABIS:
        path = ROOT / module / ".cxx/tools" / variant / abi / "compile_commands.json"
        entries = json.loads(path.read_text())
        graph = (Path(entries[0]["directory"]) / "build.ninja").read_text()
        yield abi, [entry["file"] for entry in entries], graph


def check_graph(build_type="release"):
    for abi, files, graph in sources("app", "play"+build_type.capitalize()):
        assert not any("/vendor/mbelib/" in f or "/dmr/codec/" in f or f.endswith(("/ysf/codec.cpp", "/dstar/codec.cpp")) for f in files), abi
        assert any(f.endswith("/dstar_pool_route_jni.cpp") for f in files)
        assert any(f.endswith("/ambe_half_rate.cpp") for f in files)
        assert any(f.endswith("/ysf/speech.cpp") for f in files)
        assert any(f.endswith("/dmr/aes_variant.c") for f in files)
        assert "libzare_mbelib.a" not in graph and "libzare_dmr_codec.a" not in graph
        assert "libzare_ysf_codec.a" not in graph
        assert "libzare_dmr_aes.a" in graph and "libzare_ysf_recovery.a" in graph
        print(f"PASS Play {abi}: compile graph excludes mbelib/codec adapters")
    for abi, files, graph in sources("voice-plugin", build_type):
        assert any("/vendor/mbelib/" in f for f in files)
        assert any(f.endswith("/dmr/codec/dmr_codec.cpp") for f in files)
        assert any(f.endswith("/ysf/codec.cpp") for f in files)
        assert any(f.endswith("/dstar/codec.cpp") for f in files)
        assert any(f.endswith("/ambe3600x2400.c") for f in files)
        assert not any("/tiny-aes/" in f or "/dsdcc-dmr/" in f or f.endswith(("/dmr_engine.cpp", "/dmr_privacy.cpp", "/ysf/speech.cpp")) for f in files)
        assert "libzare_mbelib.a" in graph and "libzare_dmr_codec.a" in graph and "libzare_ysf_codec.a" in graph
        assert "libzare_dmr_aes.a" not in graph and "libzare_dmr.a" not in graph
        print(f"PASS plugin {abi}: codec-only compile graph")


def check_plugin(path):
    with zipfile.ZipFile(path) as z, tempfile.TemporaryDirectory() as tmp:
        libs = [n for n in z.namelist() if n.startswith("lib/") and n.endswith(".so")]
        for abi in ABIS:
            names = {n.split("/")[-1] for n in libs if n.split("/")[1] == abi}
            assert "libzare_voice.so" in names
            assert names <= {"libzare_voice.so", "libc++_shared.so"}
            local = Path(tmp) / "libzare_voice.so"
            local.write_bytes(z.read(f"lib/{abi}/libzare_voice.so"))
            symbols = elf(local, "--dyn-syms")
            assert "mbe_processAmbe2450Dataf" in symbols and "mbe_processImbe4400Data" in symbols and "mbe_processAmbe2400Data" in symbols
            assert "CodecNative_process" in symbols
            assert not re.search(r"DmrEngine|zare_aes|arc4Keystream", symbols)
            align = [int(line.split()[-1], 0) for line in elf(local, "--program-headers").splitlines()
                     if line.lstrip().startswith("LOAD ")]
            assert align and min(align) >= 16384
            print(f"PASS plugin {abi}: isolated voice library, all speech profiles")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("full", type=Path)
    parser.add_argument("play", type=Path)
    parser.add_argument("plugin", type=Path)
    parser.add_argument("bundle", type=Path)
    parser.add_argument("--build-type", choices=["debug", "release"], default="release")
    args = parser.parse_args()
    import sys
    sys.path.insert(0, str(ROOT / "tools/m17"))
    from check_variants import check
    check(args.full)
    check(args.play, False)
    check(args.bundle, False)
    check_plugin(args.plugin)
    check_graph(args.build_type)
