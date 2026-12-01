#!/usr/bin/env python3
"""Standalone source-only RSP checks. Never invokes Gradle or builds an APK."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--out', type=Path, required=True, help='Build/log directory outside the source tree')
    p.add_argument('--cmake', default='cmake')
    p.add_argument('--ninja', default='ninja')
    p.add_argument('--java-home', type=Path, required=True)
    p.add_argument('--android-jar', type=Path, required=True)
    p.add_argument('--ndk', type=Path, help='Build arm64-v8a and x86_64; omit for host-only checks')
    p.add_argument('--sanitize', action='store_true')
    p.add_argument('--firmware', action='store_true', help='Requires SDCC/sdas8051/objcopy on PATH')
    args = p.parse_args()
    out = args.out.resolve()
    if out == ROOT or ROOT in out.parents:
        p.error('--out must be outside the source tree')
    out.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ, JAVA_HOME=str(args.java_home.resolve()))
    checks = []

    def run(name, command, extra=None, cwd=ROOT):
        command = [str(x) for x in command]
        print(name, flush=True)
        result = subprocess.run(command, cwd=cwd, env=env | (extra or {}), text=True,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        (out / (name + '.log')).write_text(result.stdout)
        checks.append(dict(name=name, command=command, exit_code=result.returncode))
        (out / 'results.json').write_text(json.dumps(dict(hardware_tested=False, checks=checks), indent=2) + '\n')
        if result.returncode:
            print(result.stdout, file=sys.stderr)
            raise SystemExit(result.returncode)
        return result.stdout

    run('source-integrity', [sys.executable, ROOT/'tools/rsp/verify_sources.py'])
    common = [args.cmake, '-S', ROOT/'native/rsp', '-G', 'Ninja',
              '-DCMAKE_MAKE_PROGRAM=' + args.ninja, '-DCMAKE_BUILD_TYPE=Debug']
    host = out/'host'
    run('host-configure', common + ['-B', host])
    run('host-build', [args.cmake, '--build', host, '-j', '4'])
    ctest = str(Path(args.cmake).with_name('ctest')) if '/' in args.cmake else 'ctest'
    run('host-tests', [ctest, '--test-dir', host, '--output-on-failure'])
    classes = out/'classes'; classes.mkdir(exist_ok=True)
    sources = [p for p in sorted((ROOT/'tools/rsp/android').rglob('*.java')) if p.name != 'NativeRsp.java']
    sources += [ROOT/'app/src/main/java/dev/carpathian/sdr/rsp/NativeRsp.java', ROOT/'tools/rsp/JniCheck.java']
    run('java-compile', [args.java_home/'bin/javac', '-Xlint:all', '-cp', args.android_jar,
                         '-d', classes] + sources)
    run('jni-tests', [args.java_home/'bin/java', '-Djava.library.path=' + str(host), '-cp', classes, 'JniCheck'])
    run('jni-rsp1b-tests', [args.java_home/'bin/java', '-Djava.library.path=' + str(host), '-cp', classes, 'JniCheck', 'rsp1b'],
        {'ZARE_RSP_MOCK_MODEL': 'RSP1B'})
    if args.sanitize:
        asan = out/'sanitized'
        flags = '-fsanitize=address,undefined -fno-omit-frame-pointer'
        run('sanitized-configure', common + ['-B', asan, '-DCMAKE_CXX_FLAGS=' + flags,
            '-DCMAKE_C_FLAGS=' + flags, '-DCMAKE_EXE_LINKER_FLAGS=' + flags])
        run('sanitized-build', [args.cmake, '--build', asan, '-j', '4'])
        # LeakSanitizer does not work under the host ptrace sandbox. No leak-test claim.
        run('sanitized-tests', [ctest, '--test-dir', asan, '--output-on-failure'],
            {'ASAN_OPTIONS': 'detect_leaks=0'})
    if args.ndk:
        llvm = args.ndk/'toolchains/llvm/prebuilt/linux-x86_64/bin'
        for abi in ['arm64-v8a', 'x86_64']:
            build = out/abi
            run(abi+'-configure', common + ['-B', build,
                '-DCMAKE_TOOLCHAIN_FILE=' + str(args.ndk/'build/cmake/android.toolchain.cmake'),
                '-DANDROID_ABI=' + abi, '-DANDROID_PLATFORM=android-26', '-DANDROID_STL=c++_static'])
            run(abi+'-build', [args.cmake, '--build', build, '-j', '4'])
            library = build/'libzare_rsp_probe.so'
            headers = run(abi+'-elf', [llvm/'llvm-readelf', '-lW', library])
            loads = [line.split() for line in headers.splitlines() if line.strip().startswith('LOAD ')]
            assert loads and all(int(row[-1], 16) >= 16384 for row in loads), 'ELF alignment below 16 KiB'
            symbols = run(abi+'-exports', [llvm/'llvm-nm', '-D', '--defined-only', library])
            names = [line.split()[-1] for line in symbols.splitlines() if line.strip()]
            assert set(names) == {
                'Java_dev_carpathian_sdr_rsp_NativeRsp_' + method
                for method in ('create', 'open', 'openWithAutoIf', 'openFm', 'uploadFirmware', 'read',
                               'configure', 'configureWithAutoIf', 'preview', 'cancel', 'close')
            }, names
    if args.firmware:
        fw = out/'firmware'
        run('firmware-reproducibility', ['make', '-C', ROOT/'native/vendor/openrsp-3.15.2-46/firmware/src',
                                       'check', 'O=' + str(fw)])
        run('firmware-image-match', [sys.executable, ROOT/'tools/rsp/verify_sources.py',
                                    '--firmware', fw/'repro_a/fw_common.bin'])
    print('PASS: requested source-only checks. No physical USB/RF/Android execution or APK build.')

if __name__ == '__main__':
    main()
