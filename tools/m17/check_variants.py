"""Check M17, DMR and Codec 2 notices in the actual store packages."""
import argparse
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]
ABIS = {"arm64-v8a", "x86_64"}
VOICE_SYMBOLS = ("mbe_processAmbe2450Dataf", "mbe_processImbe4400Data", "mbe_processAmbe2400Data")
KEY_SYMBOLS = ("zare_aes256_block", "applyMotorolaBasicPrivacy", "arc4Keystream")
NOTICES = ("Codec2-speech-NOTICE.md", "Codec2-speech-KISS-FFT.txt", "Codec2-speech-LGPL-2.1.txt")


def elf(path, flag):
    return subprocess.check_output(["readelf", "--wide", flag, path], text=True)


def check(path, built_in=True):
    with zipfile.ZipFile(path) as archive, tempfile.TemporaryDirectory() as tmp:
        prefix = "base/" if path.suffix == ".aab" else ""
        libs = [n for n in archive.namelist() if n.startswith(prefix + "lib/") and n.endswith(".so")]
        assert {n.split("/")[-2] for n in libs} == ABIS, path
        for name in NOTICES:
            assert archive.read(prefix + "assets/licenses/" + name) == (ROOT / "licenses" / name).read_bytes()
        dex = [n for n in archive.namelist() if re.fullmatch(prefix + ("dex/" if prefix else "") + r"classes\d*\.dex", n)]
        contents = b"".join(archive.read(n) for n in dex)
        assert b"Ldev/carpathian/sdr/M17Speech;" in contents
        assert b"zare-dmr-vault-v1" in contents, path
        for abi in sorted(ABIS):
            symbols = {}
            for entry in libs:
                if entry.split("/")[-2] != abi:
                    continue
                name = entry.split("/")[-1]
                local = Path(tmp) / name
                local.write_bytes(archive.read(entry))
                exported = elf(local, "--dyn-syms")
                symbols[name] = exported
                if name == "libsdr_m17_speech.so":
                    assert not re.search(r"mbe_|dmr", exported, re.I)
                    needed = set(re.findall(r"Shared library: \[(.*?)\]", elf(local, "--dynamic")))
                    assert "libc.so" in needed and needed <= {"libc.so", "libm.so", "libdl.so"}
                    align = [int(line.split()[-1], 0) for line in elf(local, "--program-headers").splitlines()
                             if line.lstrip().startswith("LOAD ")]
                    assert align and min(align) >= 16384
            assert all("Java_dev_carpathian_sdr_M17Speech_" + s in symbols["libsdr_m17_speech.so"]
                       for s in ("open", "decode", "close"))
            assert "Java_dev_carpathian_sdr_M17PoolNative_attach" in symbols["libsdr_dsp.so"]
            assert "DstarPoolNative_read" in symbols["libsdr_dsp.so"]
            dmr = symbols["libsdr_dmr.so"]
            assert ("DstarFullSpeech_decode" in dmr) == built_in
            assert all("NativeDmr_" + s in dmr for s in ("open", "readData", "readEvent"))
            assert all(s in dmr for s in KEY_SYMBOLS), (path, abi)
            assert "YsfRecovery_read" in dmr and "NativeDmr_readSpeech" in dmr
            if built_in:
                assert all(s in dmr for s in VOICE_SYMBOLS), (path, abi)
            else:
                assert all(not re.search(r"\bmbe_\w+", exported) for exported in symbols.values()), (path, abi)
            print(f"PASS {path.name} {abi}: M17 voice, DMR data/events/keys, built-in mbelib={built_in}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("packages", nargs="+", type=Path)
    parser.add_argument("--play", action="store_true", help="Require no built-in mbelib")
    args = parser.parse_args()
    for package in args.packages:
        check(package, not args.play)
