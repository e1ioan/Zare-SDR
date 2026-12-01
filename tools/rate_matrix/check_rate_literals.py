#!/usr/bin/env python3
"""Fail acquisition-clock literals in first-party decoder and consumer code."""
import re
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[2]
CORE = ROOT / "core/src/main/kotlin/dev/carpathian/sdr/core/decoders"
NATIVE = ROOT / "app/src/main/cpp"
APP = ROOT / "app/src/main/java/dev/carpathian/sdr"
NUMBER = r"(?<![\w.])(?:[0-9][\d'_]*(?:\.[\d'_]+)?(?:[eE][+-]?\d+)?)[uUlLfF]*(?![\w.])"
CLOCK = r"\b(?:\w*(?:rate|clock)|fs|sps)\b"
COMPARE = r"(?:==|!=|<=|>=|<|>)"
STRIP = re.compile(r'(?s)/\*.*?\*/|//[^\n]*|"""[\s\S]*?"""|"(?:\\.|[^"\\])*"')
DECLARED = {int(v) for v in re.findall(r"SDR_INPUT_RATE\((\d+)", (ROOT/"native/common/input_rates.def").read_text())}
# Fixed DSP clocks have decoder-local identity/conversion paths. These are outputs.
PROCESSING = {8000,12000,16000,24000,32000,44100,48000,64000,96000,128000,171000,256000,960000,1152000}

def scan(code):
    code = STRIP.sub(lambda m: "\n"*m.group().count("\n")+" ", code)
    findings = []
    for token in re.finditer(NUMBER, code):
        word = token.group().rstrip("fFuUlL").replace("_","").replace("'","")
        try: value = float(word)
        except ValueError: continue
        if not (8000 <= value <= 10000000): continue
        start, end = token.span()
        before, after = code[max(0,start-120):start], code[end:end+100]
        # A literal acquisition clock can hide in a declaration, table, argument or switch.
        if value in DECLARED:
            findings.append((code.count("\n",0,start)+1,token.group()))
            continue
        if value in PROCESSING: continue
        if (re.search(CLOCK+r"\s*"+COMPARE+r"\s*$",before,re.I) or
            re.match(r"\s*"+COMPARE+r"\s*"+CLOCK,after,re.I) or
            re.search(r"\bcase\s*$",before,re.I) or
            re.match(r"\s*->",after) or
            re.search(CLOCK+r"\s*=\s*$",before,re.I) or
            re.search(r"\b\w*(?:rates|clocks)\w*\s*=\s*(?:intArrayOf|arrayOf|setOf|listOf)\([^)]*$",before,re.I) or
            re.search(CLOCK+r"\s+(?:!in|in)\s+(?:listOf|setOf)\([^)]*$",before,re.I)):
            findings.append((code.count("\n",0,start)+1,token.group()))
    return findings

def sources():
    for folder in [CORE,NATIVE,*(ROOT/"native"/d for d in ("dmr","balloon","horus","wenet"))]:
        for f in sorted(folder.rglob("*")):
            if f.suffix in (".h",".cpp",".kt",".c") and not {"vendor","test","tests"}.intersection(f.relative_to(folder).parts):
                yield f
    for pattern in ("*PoolRoute.kt","*Receiver.kt","DecoderTuning.kt","DecoderProfiles.kt","DecoderActions.kt","DecoderSelection.kt"):
        yield from sorted(APP.glob(pattern))

def main():
    if "--self-test" in sys.argv:
        for statement in ["if (rate == 2_400_000)","switch(rate) { case 6144000: }","val clocks = setOf(8_192_000)",
                          "if (inputRate == 2345678)", "if (3.2e6 == fs)", "switch(clock) { case 2457600: }", "val inputRates = listOf(2_351_234)"]:
            assert scan(statement),statement
        assert not scan('// rate == 2000000\nreturn rate_conversion::feasible(input, output, taps);')
        print("PASS acquisition-clock guard mutation cases")
        return
    failed=False
    for f in sources():
        for line,literal in scan(f.read_text()):
            print(f"{f.relative_to(ROOT)}:{line}: acquisition-clock literal {literal}")
            failed=True
    if failed: sys.exit(1)
    print("PASS decoder/consumer source clock policy")
if __name__=="__main__": main()
