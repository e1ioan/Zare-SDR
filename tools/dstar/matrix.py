"""Exercise reference IQ modes using the actual Float modem and quantized input."""

from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import re, subprocess, sys

here = Path(__file__).resolve().parent
root = here.parents[1]
rates = map(
    int,
    re.findall(
        r"^SDR_INPUT_RATE\((\d+)",
        (root / "native/common/input_rates.def").read_text(),
        re.M,
    ),
)


def run(case):
    rate, fmt = case
    offset = (0, int(rate) // 7, -int(rate) // 9)[fmt]
    subprocess.run(
        [sys.argv[1], str(here / "mmdvm.bin"), str(rate), str(fmt), str(offset)],
        check=True,
    )


with ThreadPoolExecutor(max_workers=3) as pool:
    list(pool.map(run, [(r, f) for r in rates for f in range(3)]))
