#!/usr/bin/env python3
"""WP2 source-only host validation using a verified 0.40.41 ZIP and cached tools."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import csv
import hashlib
import json
import os
from pathlib import Path
import shlex
import subprocess
from zipfile import ZipFile

from run_tests import fixture_channels, floats

ROOT = Path(__file__).resolve().parents[2]
HERE = ROOT / 'tools/acars'
NATIVE = ROOT / 'app/src/main/cpp'
BASELINE_SHA = '7b7e5b0d2cfe74bb294352a4f5eed67622f982fc20b6f52c54ebab7005e6f26e'
COMPAT_SHA = 'a02ada0b1d699347aebfc2890c608df7e6f5e89aa8cfb96bec94d0b9c8edd63e'


def verify(path, expected):
    with path.open('rb') as stream:
        actual = hashlib.file_digest(stream, 'sha256').hexdigest()
    if actual != expected:
        raise ValueError(f'Unexpected SHA-256 for {path}: {actual}')


def run(command, log, *, environment=None, allow_failure=False):
    command = [str(arg) for arg in command]
    with log.open('w') as out:
        print('+ ' + shlex.join(command), file=out, flush=True)
        result = subprocess.run(command, cwd=ROOT, stdout=out, stderr=subprocess.STDOUT,
                                env=environment, check=not allow_failure)
    return result.returncode


def jars(cache):
    def jar(group, artifact, version):
        matches = list((cache / group / artifact / version).rglob(f'{artifact}-{version}.jar'))
        if len(matches) != 1:
            raise ValueError(f'Expected one cached {artifact} {version} in {cache}')
        return matches[0]
    kotlin = 'org.jetbrains.kotlin'
    return [jar(kotlin, name, '2.1.20') for name in (
        'kotlin-compiler-embeddable', 'kotlin-stdlib', 'kotlin-script-runtime',
        'kotlin-test', 'kotlin-test-junit',
    )] + [
        jar(kotlin, 'kotlin-reflect', '1.6.10'),
        jar('org.jetbrains.intellij.deps', 'trove4j', '1.0.20200330'),
        jar('org.jetbrains', 'annotations', '13.0'),
        jar('org.jetbrains.kotlinx', 'kotlinx-coroutines-core-jvm', '1.8.0'),
        jar('junit', 'junit', '4.13.2'),
        jar('org.hamcrest', 'hamcrest-core', '1.3'),
    ]


def compile_kotlin(java, cache, source, work, *harnesses):
    work.mkdir(parents=True, exist_ok=True)
    cp = os.pathsep.join(map(str, jars(cache)))
    main = source / 'main/kotlin/dev/carpathian/sdr/core/decoders'
    test = source / 'test/kotlin/dev/carpathian/sdr/core/decoders/acars'
    files = [main / n for n in (
        'PacketApi.kt', 'IqPacketApi.kt', 'IqTelemetry.kt', 'PacketHost.kt', 'IqPacketHost.kt',
    )]
    files += [path for path in (main / 'PcmWork.kt', main.parent / 'ProcessingRates.kt', main.parent / 'IqRatePlan.kt') if path.exists()]
    files += sorted((main / 'acars').glob('*.kt')) + sorted(test.glob('*.kt'))
    files += [HERE / name for name in harnesses]
    run([java, '-Xmx512m', '-cp', cp, 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
         '-jvm-target', '17', '-no-stdlib', '-no-reflect', '-classpath', cp, '-d', work,
         *files], work / 'compile.log')
    return os.pathsep.join(map(str, [work, cp, source / 'test/resources']))


def independent_oracle(work):
    fixture = ROOT / 'core/src/test/resources/decoders/acars'
    for name, digest in json.loads((fixture / 'SHA256SUMS.json').read_text()).items():
        verify(ROOT / name, digest)
    with ZipFile(HERE / 'vendor/acarsdec-a417fa27.zip') as archive:
        archive.extractall(work / 'upstream')
    upstream = next((work / 'upstream').iterdir())
    assert (upstream / 'test.wav').read_bytes() == (fixture / 'acarsdec-test.wav').read_bytes()
    binary = work / 'independent-acarsdec'
    run(['gcc', '-O2', '-ffunction-sections', '-fdata-sections', '-Wl,--gc-sections',
         '-pthread', '-I', upstream, HERE / 'oracle_driver.c',
         *[upstream / n for n in ('acars.c', 'msk.c', 'statsd.c')], '-lm', '-o', binary],
        work / 'independent-build.log')
    channels = fixture_channels()
    audio = work / 'oracle.f32'
    floats(audio, (channels[c][n] for n in range(len(channels[0])) for c in range(4)))
    log = work / 'independent-oracle.log'
    run([binary, audio], log)
    assert sorted(log.read_text().splitlines()[1:]) == sorted(
        (fixture / 'oracle-expected.txt').read_text().splitlines())
    print('Independent upstream oracle: 7/7 exact golden blocks', flush=True)


def sweep(java, cp, native, compat, work, jobs):
    def level(db):
        log = work / f'level-{db}.log'
        run([java, '-Xmx128m', f'-Djava.library.path={native}', '-cp', cp,
             'AcarsPoolValidationKt', 'sweep', db, *(['--compat'] if compat else [])], log)
        row = log.read_text().splitlines()[-1].split(',')
        if len(row) != 5 or int(row[0]) != db:
            raise ValueError(f'Unexpected sweep output: {row}')
        return row
    with ThreadPoolExecutor(max_workers=jobs) as workers:
        rows = list(workers.map(level, range(-40, -111, -2)))
    write_sweep(work, rows, compat)


def write_sweep(work, rows, compat):
    import matplotlib
    matplotlib.use('Agg')
    import matplotlib.pyplot as plt

    names = ['Pool CS16 at 2.000 MS/s', 'Pinned host adapter to 1.024 MS/s CU8',
             'Direct RTL-equivalent 1.024 MS/s CU8',
             'Pool A14 at 2.000 MS/s, −80 dBFS noise']
    with (work / 'sweep.csv').open('w', newline='') as out:
        writer = csv.writer(out)
        writer.writerow(['wanted_dbfs', 'pool_cs16', 'host_adapter_cu8', 'rtl_equivalent_cu8', 'pool_a14'])
        writer.writerows(rows)
    levels = [int(r[0]) for r in rows]
    fig, ax = plt.subplots(figsize=(9, 4.8), layout='constrained')
    crossings = {}
    for i, name in enumerate(names, 1):
        if i == 2 and not compat:
            continue
        results = [int(r[i]) for r in rows]
        passing = [value >= 90 for value in results]
        assert passing[0], f'High-level control failed: {name}'
        first = next((j for j, ok in enumerate(passing) if not ok), None)
        crossings[name] = {
            'last_at_or_above_90_before_first_failure_dbfs': levels[first - 1] if first else levels[-1],
            'first_below_90_dbfs': levels[first] if first is not None else None,
            'recrosses_90': any(passing[first + 1:]) if first is not None else False,
        }
        ax.plot(levels, results, marker='.', label=name)
    ax.axhline(90, color='0.5', linestyle='--', linewidth=1)
    ax.set(xlabel='Wanted carrier level (dBFS)', ylabel='Exact frames recovered out of 100',
           title='ACARS host sweep · −3 dBFS neighbor at +400 kHz', ylim=(-3, 103))
    ax.grid(alpha=0.25)
    ax.legend(loc='lower right')
    fig.savefig(work / 'sweep.svg')
    plt.close(fig)
    (work / 'sweep-crossings.json').write_text(json.dumps(crossings, indent=2) + '\n')
    if compat:
        key = 'last_at_or_above_90_before_first_failure_dbfs'
        assert crossings[names[0]][key] <= crossings[names[1]][key]
        reference = HERE / 'wp2_sweep_expected.json'
        if reference.exists():
            expected = json.loads(reference.read_text())
            for name in expected.keys() & crossings.keys():
                result = crossings[name]
                assert abs(result[key] - expected[name][key]) <= 2, (name, result)
    print(json.dumps(crossings, indent=2), flush=True)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--baseline-zip', type=Path, required=True)
    p.add_argument('--compat-zip', type=Path, help='pinned earlier adapter handoff, host-only')
    p.add_argument('--work', type=Path, required=True)
    p.add_argument('--java-home', type=Path, required=True)
    p.add_argument('--gradle-cache', type=Path,
                   default=Path.home() / '.gradle/caches/modules-2/files-2.1')
    p.add_argument('--cxx', default='g++')
    p.add_argument('--sweep', action='store_true')
    p.add_argument('--jobs', type=int, default=4)
    p.add_argument('--tsan', action='store_true')
    a = p.parse_args()
    work = a.work.resolve()
    if work.is_relative_to(ROOT):
        p.error('Use an output directory outside the source tree')
    work.mkdir(parents=True, exist_ok=True)
    verify(a.baseline_zip, BASELINE_SHA)
    old = work / 'baseline'
    with ZipFile(a.baseline_zip) as z:
        for name in z.namelist():
            if name.startswith('AndroidSDR/core/src/') or name == 'AndroidSDR/app/src/main/cpp/acars_frontend.cpp':
                z.extract(name, old)
    old /= 'AndroidSDR'
    compat_sources = []
    compat_flags = []
    if a.compat_zip:
        verify(a.compat_zip, COMPAT_SHA)
        with ZipFile(a.compat_zip) as z:
            for name in ('cu8_adapter.cpp', 'cu8_adapter.h'):
                z.extract('files/native/rsp/' + name, work / 'compat')
        compat = work / 'compat/files/native/rsp'
        compat_sources = [compat / 'cu8_adapter.cpp']
        compat_flags = ['-DWP2_HAS_COMPAT', '-I', compat]
    java = a.java_home.resolve() / 'bin/java'
    jni = ['-I', a.java_home.resolve() / 'include', '-I', a.java_home.resolve() / 'include/linux']
    old_lib = work / 'baseline-lib'
    new_lib = work / 'current-lib'
    old_lib.mkdir(exist_ok=True)
    new_lib.mkdir(exist_ok=True)
    flags = [a.cxx, '-std=c++17', '-O3', '-ffp-contract=off', '-pthread', '-Wall', '-Wextra', '-Werror']
    shared = [*flags, '-shared', '-fPIC', *jni]
    sources = [NATIVE / 'consumers/acars_consumer.cpp', NATIVE / 'pool/iq_pool.cpp']
    run([*shared, old / 'app/src/main/cpp/acars_frontend.cpp', '-o', old_lib / 'libsdr_acars.so'],
        work / 'baseline-native.log')
    run([*shared, NATIVE / 'acars_frontend.cpp', '-o', new_lib / 'libsdr_acars.so'],
        work / 'current-native.log')
    run([*shared, '-I', NATIVE, *compat_flags, *sources, HERE / 'acars_pool_host_jni.cpp',
         *compat_sources, '-o', new_lib / 'libacars_pool_host.so'], work / 'host-jni.log')
    for mode, args, additional in [
        ('plain', [], []),
        ('asan-ubsan', ['-O2', '-fno-pie', '-no-pie', '-fsanitize=address,undefined',
                        '-fno-sanitize-recover=all'], []),
        ('allocations', ['-DWP2_ALLOCATIONS', '-fno-builtin-malloc', '-fno-builtin-free'],
         [ROOT / 'tools/wp1_dsp/allocations.cpp']),
    ] + ([('tsan', ['-O2', '-fno-pie', '-no-pie', '-fsanitize=thread'], [])] if a.tsan else []):
        binary = work / mode
        run([*flags, '-pedantic', '-g', '-fno-omit-frame-pointer', *args, '-I', NATIVE,
             '-I', NATIVE / 'pool', *sources, HERE / 'acars_pool_test.cpp', *additional,
             '-o', binary], work / f'{mode}-build.log')
        run([binary], work / f'{mode}.log', environment={**os.environ, 'ASAN_OPTIONS': 'detect_leaks=0'})
    old_cp = compile_kotlin(java, a.gradle_cache, old / 'core/src', work / 'baseline-classes',
                            'AcarsPoolGolden.kt')
    cp = compile_kotlin(java, a.gradle_cache, ROOT / 'core/src', work / 'current-classes',
                        'AcarsPoolGolden.kt', 'AcarsPoolValidation.kt', 'AcarsNativeComparison.kt')
    def jvm(lib, classpath):
        return [java, '-Xmx256m', f'-Djava.library.path={lib}', '-cp', classpath]
    baseline = work / 'legacy-oracle.tsv'
    with baseline.open('w') as out:
        subprocess.run([*map(str, jvm(old_lib, old_cp)), 'AcarsPoolGoldenKt'],
                       cwd=ROOT, stdout=out, check=True)
    run([*jvm(new_lib, cp), 'AcarsPoolValidationKt', 'parity', baseline], work / 'parity.log')
    regression = subprocess.check_output([*map(str, jvm(new_lib, cp)), 'AcarsPoolGoldenKt'], cwd=ROOT)
    assert regression == baseline.read_bytes(), 'Rebuilt legacy changed its frame oracle'
    (work / 'current-legacy.tsv').write_bytes(regression)
    prefix = 'dev.carpathian.sdr.core.decoders.acars.'
    run([*jvm(new_lib, cp), 'org.junit.runner.JUnitCore',
         *[prefix + x for x in ('AcarsTest', 'AcarsIqTest', 'AcarsOptimizationTest')]], work / 'junit.log')
    run([*jvm(new_lib, cp), 'AcarsNativeComparisonKt'], work / 'legacy-regression.log')
    independent_oracle(work)
    if a.sweep:
        sweep(java, cp, new_lib, bool(a.compat_zip), work, a.jobs)
    print(f'WP2 host validation passed. Results in {work}')


if __name__ == '__main__':
    main()
