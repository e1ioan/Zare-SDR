#!/usr/bin/env python3
"""Compare split production builds with the unmodified 235 oracle.

The caller prepares the existing generated .dis fixtures with
run_validation.py/run_aes_validation.py/run_aes128_validation.py/run_arc4_validation.py
and generate-aes (BP). All fixture/speech bytes and logs stay outside source.
"""
import argparse
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[2]


def run(command, **kwargs):
    return subprocess.run(list(map(str, command)), check=True, **kwargs)


def lines(executable, fixture, profile, chunk, override=False, show_codec=False):
    command = [executable, fixture, profile, chunk]
    if override:
        command.append("override")
    result = run(command, capture_output=True, text=True)
    if show_codec:
        for row in result.stderr.splitlines():
            if row.startswith("external exact"):
                print(f"  {row}", flush=True)
    return {kind: [row for row in result.stdout.splitlines() if row.startswith(kind + " ")]
            for kind in ("U", "A", "C")}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    for arg in ("baseline", "on", "off", "fixtures"):
        p.add_argument("--" + arg, required=True, type=Path)
    a = p.parse_args()
    on, off = (b / "dmr_speech_split_probe" for b in (a.on, a.off))
    for exe in (a.baseline, on, off):
        assert exe.is_file(), exe
    cases = {
        "dmr_it_8": -1, "clear": -1, "mobile-clear": -1,
        "bp-42": 0x100, "bp-42-mobile": 0x100,
        "aes": 0x25, "mobile": 0x25, "aes128": 0x24, "aes128-mobile": 0x24,
        "arc4": 0x21, "arc4-mobile": 0x21, "arc4-silence": 0x21,
        "clear-silence": -1, "mixed-aes": 0x25,
    }
    total = 0
    for name, profile in cases.items():
        fixture = a.fixtures / (name + ".dis")
        oracle = lines(a.baseline, fixture, profile, 317)
        full = lines(on, fixture, profile, 317, show_codec=True)
        bare = lines(off, fixture, profile, 317)
        assert full == oracle, (name, {k: (len(full[k]), len(oracle[k]))
                                        for k in full if full[k] != oracle[k]})
        assert bare["U"] == full["U"] and bare["C"] == full["C"] and not bare["A"], name
        assert lines(off, fixture, profile, 1) == bare, (name, "fragmentation")
        if name == "mixed-aes":
            starts = [c.split() for c in bare["C"] if c.startswith("C 0 ")]
            assert len({c[9] for c in starts}) >= 2 and len({c[10] for c in starts}) >= 2
            assert {u.split()[5] for u in bare["U"]} == {"0", "1"}
        total += len(bare["U"])
        print(f"{name}: {len(bare['U'])} exact units and ON PCM, {len(bare['C'])} call events", flush=True)
    print(f"Total: {total} bit/quality/clock/PCM comparisons against 235")
    for name, profile in [
        ("bp-42", -1), ("aes", -1), ("aes128", -1), ("arc4", -1),
        ("unsupported", 0x25), ("bad-crc", 0x25), ("bad-fec", 0x25),
        ("wrong-id", 0x25), ("wrong-target", 0x25), ("wrong-fid", 0x25),
        ("missing", 0x25), ("lost-sync", 0x25),
        ("unsupported-clear-flags", 0x25), ("wrong-target-clear-flags", 0x25),
        ("wrong-fid-clear-flags", 0x25), ("bad-crc-clear-flags", 0x25),
        ("bad-fec-clear-flags", 0x25),
    ]:
        for override in (False, True):
            fixture = a.fixtures / (name + ".dis")
            full = lines(on, fixture, profile, 317, override)
            bare = lines(off, fixture, profile, 317, override)
            assert full["U"] == bare["U"] and not bare["A"], (name, override)
            # Every Unit row has protected classification then key-applied
            # flag. In the probe all unkeyed protected units are rejected.
            if name == "lost-sync":
                assert bare["U"] and all(int(row.split()[2]) < 4800+6*1440+11*17280
                                         for row in bare["U"])
            else:
                assert not bare["U"], (name, override)
                if not override:
                    assert not full["A"], name
        print(f"{name}: absent/invalid context gate passed (override on/off)", flush=True)


if __name__ == "__main__":
    main()
