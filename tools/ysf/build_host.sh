#!/usr/bin/env bash
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
out=$(mkdir -p "$1" && cd "$1" && pwd)
cd "$root"
m=native/vendor/mbelib
flags=(-O2 -ffp-contract=off -fdata-sections -ffunction-sections)
for name in mbelib ecc ambe3600x2450 imbe7200x4400; do
    cc "${flags[@]}" -c "$m/$name.c" -o "$out/$name.o"
done
c++ -std=c++17 "${flags[@]}" -Wl,--gc-sections \
    tools/ysf/host.cpp native/ysf/modem.cpp native/ysf/speech.cpp native/ysf/codec.cpp native/common/ambe_half_rate.cpp \
    "$out"/{mbelib,ecc,ambe3600x2450,imbe7200x4400}.o -pthread -lm -o "$out/ysf-host"
c++ -std=c++17 -O2 tools/ysf/lifecycle.cpp native/ysf/modem.cpp -pthread -o "$out/ysf-lifecycle"
