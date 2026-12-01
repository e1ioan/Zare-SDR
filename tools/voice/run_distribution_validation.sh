#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")/../.."
./gradlew "$@" :core:test :app:testFullDebugUnitTest :app:testPlayDebugUnitTest \
    :app:assembleFullRelease :app:assemblePlayRelease :app:bundlePlayRelease \
    :voice-plugin:assembleRelease

apk() {
    local directory=$1
    local paths=("$directory"/*.apk)
    if [[ ${#paths[@]} != 1 || ! -f ${paths[0]} ]]; then
        echo "Expected one APK in $directory" >&2
        return 1
    fi
    printf '%s\n' "${paths[0]}"
}
python3 tools/voice/check_distribution.py \
    "$(apk app/build/outputs/apk/full/release)" \
    "$(apk app/build/outputs/apk/play/release)" \
    "$(apk voice-plugin/build/outputs/apk/release)" \
    app/build/outputs/bundle/playRelease/app-play-release.aab
out=$(mktemp -d)
trap 'rm -r "$out"' EXIT
bash tools/voice/run_codec_contract.sh "$out"
