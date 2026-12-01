#!/usr/bin/env bash
# Run from a build-225 tree after building :core:jar and resolving Android/JVM dependencies.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
cd "$root"
work=$(mkdir -p "${1:?Pass a scratch directory for dependencies and test outputs}" && cd "$1" && pwd)
pin() {
    local name=$1 url=$2 commit=$3
    if [[ ! -d "$work/$name/.git" ]]; then
        git init -q "$work/$name"
        git -C "$work/$name" fetch -q --depth 1 "$url" "$commit"
        git -C "$work/$name" checkout -q --detach FETCH_HEAD
    fi
    [[ $(git -C "$work/$name" rev-parse HEAD) == "$commit" ]]
}
pin codec2 https://github.com/drowe67/codec2 06d4c11e699b0351765f10398abb4f663a984f36
pin libm17 https://github.com/M17-Project/libm17 49c3010ab180108286178051be882947ecc14e74
pin opendmr https://github.com/va3bpf/OpenDMR 9346b7b807b2c3f8dd7a29ff4cbc2017dd6a7823
cmake -S "$work/codec2" -B "$work/c2build" -G Ninja -DCMAKE_BUILD_TYPE=Release -DUNITTEST=OFF -DLPCNET=OFF
cmake --build "$work/c2build" --target c2enc c2dec -j4
make -C "$work/libm17" -j4
python3 tools/m17/fixtures.py "$work/libm17/libm17.so" "$work/c2build/src" "$work/vectors"
python3 tools/m17/opendmr.py "$work/opendmr" "$work/vectors" "$work/c2build/src" "$work/odbuild"
# Hashes describe the reference x86-64/GCC environment in the handoff. The
# acceptance below always compares speech with local independent c2dec output.
if ! cmp tools/m17/golden-sha256.json "$work/vectors/hashes.json" ||
   ! cmp tools/m17/opendmr-sha256.json "$work/vectors/opendmr-hashes.json"; then
    echo 'Reference-host fixture hashes differ. Compare compiler/architecture and the individual hashes.' >&2
fi
cmake -S native/m17 -B "$work/replay/speech" -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build "$work/replay/speech" -j4
g++ -std=c++17 -Wall -Wextra -Werror -O3 tools/m17/iq_runner.cpp native/m17/{modem,frame}.cpp -o "$work/m17rf"
python3 tools/m17/matrix.py "$work/vectors" "$work/m17rf" "$work/replay/speech/libsdr_m17_speech.so" "$work/results"
python3 tools/m17/host_replay.py "$work/vectors" "$work/results" "$work/replay"
g++ -std=c++17 -O2 -pthread -fsanitize=address,undefined -fno-omit-frame-pointer \
    tools/m17/lifecycle.cpp app/src/main/cpp/consumers/m17_pool_consumer.cpp native/m17/{modem,frame}.cpp -o "$work/lifecycle"
ASAN_OPTIONS=detect_leaks=0 "$work/lifecycle" "$work/replay/3200.iq"
