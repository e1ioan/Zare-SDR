#!/usr/bin/env bash
# Baseline DMR tests use OpenSSL 3 and pinned MMDVMHost to create repeatable protected bursts.
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
work=$(realpath "${1:?DMR scratch directory}")
oracle=$(realpath "${2:?pinned MMDVMHost checkout}")
test "$(git -C "$oracle" rev-parse HEAD)" = 94d81993023fe26a56fd4960fd0f94f4c024b31b
cd "$root"
mkdir -p "$work/include/nlohmann"
header=$work/include/nlohmann/json.hpp
if [[ ! -f "$header" ]]; then
    curl -fsSL https://raw.githubusercontent.com/nlohmann/json/v3.12.0/single_include/nlohmann/json.hpp -o "$header"
fi
echo "aaf127c04cb31c406e5b04a63f1ae89369fccde6d8fa7cdda1ed4f32dfc5de63  $header" | sha256sum -c -
cmake -S tools/dmr -B "$work" -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build "$work" --target dmr_aes_test dmr_basic_privacy_test -j3
g++ -std=c++17 -O2 -UNDEBUG -ffunction-sections -fdata-sections -Wl,--gc-sections \
    -I"$oracle" -I"$work/include" tools/dmr/generate_aes_fixture.cpp \
    "$oracle"/{RS129,BPTC19696,DMREmbeddedData,DMRLC,DMREMB,DMRSlotType,QR1676,Golay2087,Golay24128,Hamming,CRC,Utils}.cpp \
    -lcrypto -o "$work/gen"
python3 - "$work/reference.csv" <<'PY'
import random
import sys
from pathlib import Path
rng = random.Random(243)
Path(sys.argv[1]).write_text("".join(rng.randbytes(9).hex() + "\n" for _ in range(432)))
PY
for mode in clear mobile-clear aes aes128 arc4 bp-1 bp-42 bp-42-mobile bp-255 \
            unsupported bad-crc bad-fec lost-sync moto-private-aes moto-private-bad-crc; do
    "$work/gen" "$work/$mode.dis" "$mode" "$work/reference.csv"
done
"$work/dmr_aes_test" "$work/aes.dis" aes "$work/clear.dis" 0x25
"$work/dmr_aes_test" "$work/aes128.dis" aes "$work/clear.dis" 0x24
"$work/dmr_aes_test" "$work/arc4.dis" aes "$work/clear.dis" 0x21
"$work/dmr_basic_privacy_test" "$work"
