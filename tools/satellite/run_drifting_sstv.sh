#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
build=${1:?output directory}
mkdir -p "$build"
g++ -std=c++17 -O3 -pthread -Wall -Wextra -Werror -I"$root/app/src/main/cpp" \
 "$root/tools/satellite/drifting_sstv.cpp" "$root/app/src/main/cpp/pool/iq_pool.cpp" \
 "$root/app/src/main/cpp/consumers/vfo_consumer.cpp" -o "$build/drifting-sstv"
python3 - "$root" "$build" <<'PY'
import sys,pathlib,wave,array
root=pathlib.Path(sys.argv[1]);build=pathlib.Path(sys.argv[2])
with wave.open(str(root/'core/src/test/resources/decoders/robot36-16000.wav')) as w:
 assert w.getframerate()==16000 and w.getnchannels()==1 and w.getsampwidth()==2
 samples=array.array('h',w.readframes(w.getnframes()))
 (build/'robot36.f32').write_bytes(array.array('f',(v/32768 for v in samples)).tobytes())
PY
"$build/drifting-sstv" 1024000 cu8 "$build/robot36.f32" "$build/pooled-cu8.f32"
"$build/drifting-sstv" 2000000 cs16 "$build/robot36.f32" "$build/pooled-cs16.f32"
"$build/drifting-sstv" 1024000 cu8 "$build/robot36.f32" "$build/control.f32" stationary
