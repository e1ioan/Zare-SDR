#!/usr/bin/env python3
"""Compile actual core/history models and run focused host JUnit tests; no Android/APK build.
UI-dependent tests use verbatim pure helper excerpts, not Compose or Android substitutes.
Supply pinned jars from run_data_bridge_validation.py in --jars and a JDK17 in --jdk.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[2]

def main():
    p = argparse.ArgumentParser(description=__doc__)
    for name in ['work', 'jdk', 'jars']:
        p.add_argument('--' + name, type=Path, required=True)
    a = p.parse_args()
    work, jdk, jars = [x.resolve() for x in (a.work, a.jdk, a.jars)]
    if work.is_relative_to(ROOT):
        p.error('work must be outside source')
    work.mkdir(parents=True, exist_ok=True)
    pins = json.loads((ROOT / 'tools/dmr/DATA_BRIDGE_TOOLS.json').read_text())
    for row in pins['jars']:
        assert hashlib.sha256((jars / row['name']).read_bytes()).hexdigest() == row['sha256'], row['name']
    reports = []
    def run(cmd, name):
        r = subprocess.run(list(map(str, cmd)), text=True, capture_output=True)
        (work / (name + '.log')).write_text(r.stdout + r.stderr)
        if r.returncode:
            print(r.stdout + r.stderr)
            r.check_returncode()
        reports.append({'step': name, 'exitCode': r.returncode, 'stdout': r.stdout.strip()})
        print(name + ': PASS', flush=True)
    classes = work / 'java-classes'
    classes.mkdir(exist_ok=True)
    run([jdk / 'bin/javac', '-d', classes, *sorted((ROOT / 'core/src/main/java').rglob('*.java'))], 'java')
    compiler = [jdk / 'bin/java', '-cp', str(jars / '*'), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                '-no-stdlib', '-no-reflect', '-jvm-target', '17']
    cp = os.pathsep.join(map(str, [classes, jars / 'kotlin-stdlib-2.1.20.jar', jars / 'gson-2.13.1.jar']))
    core = work / 'core.jar'
    run(compiler + ['-classpath', cp, '-d', core, *sorted((ROOT / 'core/src/main/kotlin').rglob('*.kt'))], 'core')
    app = ROOT / 'app/src/main/java/dev/carpathian/sdr'
    # Keep existing timeline/export regression tests on their real pure production helpers.
    voice = (app / 'DmrVoiceContent.kt').read_text()
    labels = (app / 'DecoderPresentation.kt').read_text()
    diagnostics = (app / 'DmrDiagnostics.kt').read_text()
    strip = (app / 'DmrStatusStrip.kt').read_text()
    helper = work / 'PurePresentationHelpers.kt'
    helper.write_text('package dev.carpathian.sdr\nimport dev.carpathian.sdr.core.*\n'
        'import dev.carpathian.sdr.core.decoders.voice.*\nimport java.text.DateFormat\nimport java.util.Date\n' +
        voice[voice.index('internal fun dmrCallDetails'):voice.index('@Composable')] +
        voice[voice.index('internal fun dmrCallsCsv'):] +
        labels[labels.index('internal fun dmrProtectionLabel'):labels.index('/** Clock identity')] +
        diagnostics[diagnostics.index('internal fun dmrCallSlotLabel'):] +
        strip[strip.index('internal fun dmrChannelName'):strip.index('@Composable')])
    test_dir = ROOT / 'app/src/test/java/dev/carpathian/sdr'
    tests = [test_dir / (name + '.kt') for name in ['DmrCallContinuationTest', 'DmrCallTimelineTest', 'DmrUnreadTest']]
    tests += sorted((ROOT / 'core/src/test/kotlin/dev/carpathian/sdr/core/decoders/voice').glob('*.kt'))
    tests += [ROOT / 'core/src/test/kotlin/dev/carpathian/sdr/core' / (name + '.kt') for name in ['DmrAutoCaptureTest', 'DmrAutoNativeCaptureTest']]
    sources = [app / (name + '.kt') for name in ['DmrCallTimeline', 'DmrCallContinuation', 'DmrUnread', 'DmrMessages']]
    cp += os.pathsep + str(core) + os.pathsep + str(jars / 'junit-4.13.2.jar') + os.pathsep + str(jars / 'kotlin-test-2.1.20.jar') + os.pathsep + str(jars / 'kotlin-test-junit-2.1.20.jar')
    test_jar = work / 'tests.jar'
    run(compiler + ['-classpath', cp, '-d', test_jar, *sources, helper, *tests], 'tests')
    suites = ['dev.carpathian.sdr.' + name for name in ['DmrCallContinuationTest', 'DmrCallTimelineTest', 'DmrUnreadTest']]
    suites += ['dev.carpathian.sdr.core.decoders.voice.' + name for name in ['VoiceHostTest', 'VoiceDataHostTest', 'DmrLocationTest', 'VoicePlaybackClockTest']]
    suites += ['dev.carpathian.sdr.core.' + name for name in ['DmrAutoCaptureTest', 'DmrAutoNativeCaptureTest']]
    for suite in suites:
        run([jdk / 'bin/java', '-cp', os.pathsep.join(map(str, [test_jar, core, classes, jars / '*'])), 'org.junit.runner.JUnitCore', suite], suite.rsplit('.', 1)[1])
    (work / 'CALL_CONTINUATION_RESULT.json').write_text(json.dumps({
        'scope': 'Host core/history models and verbatim pure presentation helpers. No Android/Compose build, RF or phone test.',
        'runs': reports,
        'sourceSha256': {str(f.relative_to(ROOT)): hashlib.sha256(f.read_bytes()).hexdigest() for f in sources + tests},
    }, indent=2) + '\n')

if __name__ == '__main__':
    main()
