#!/usr/bin/env python3
"""Java-only SSTV frontend regression; optional private WAV replay, never an APK build."""
from pathlib import Path
import argparse, shutil, subprocess, wave
import numpy as np

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
FIXTURES = ROOT / 'core/src/test/resources/decoders'


def pcm16(path):
    with wave.open(str(path)) as wav:
        if wav.getnchannels() != 1 or wav.getsampwidth() != 2:
            raise ValueError('Expected mono PCM16 WAV')
        rate = wav.getframerate()
        samples = np.frombuffer(wav.readframes(wav.getnframes()), '<i2').astype(np.float64) / 32768
    if rate == 16000:
        return samples.astype('<f4')
    if rate != 64000:
        raise ValueError('This diagnostic qualifies original 16/64 kHz WAV only')
    # Exact 64->16 kHz coefficient/grid specification of PcmRateConverter.
    # Omitted initial history is zero; finite future taps are omitted/renormalized.
    k = np.arange(-24, 25)
    weights = .225 * np.sinc(.225 * k) * (.5 + .5 * np.cos(np.pi * k / 25))
    weights /= weights.sum()
    result = np.convolve(samples, weights, 'full')[24:24 + len(samples):4]
    for n in range(max(0, len(result) - 6), len(result)):
        center = 4 * n
        if center + 24 >= len(samples):
            result[n] /= weights[k < len(samples) - center].sum()
    return result.astype('<f4')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--capture', type=Path)
    parser.add_argument('--work', type=Path, required=True)
    args = parser.parse_args()
    work = args.work.resolve()
    if work.is_relative_to(ROOT):
        parser.error('Keep generated/private replay artifacts outside the source tree')
    work.mkdir(parents=True, exist_ok=True)
    classes = work / 'classes'
    classes.mkdir(exist_ok=True)
    java = shutil.which('java')
    if not java:
        raise SystemExit('A JDK 17+ is required')
    javac = shutil.which('javac')
    compile_command = [javac] if javac else [java, '-m', 'jdk.compiler/com.sun.tools.javac.Main']
    files = sorted((ROOT / 'core/src/main/java/dev/carpathian/sdr/core/decoders/robot36').glob('*.java'))
    subprocess.run([*compile_command, '-source', '17', '-target', '17', '-d', str(classes),
                    *map(str, files), str(HERE / 'RobotVisHostTest.java')], check=True)
    controls = []
    for mode in [36, 72]:
        path = work / f'robot{mode}.f32'
        pcm16(FIXTURES / f'robot{mode}-16000.wav').tofile(path)
        controls.append(path)
    command = [java, '-cp', str(classes), 'dev.carpathian.sdr.core.decoders.robot36.RobotVisHostTest',
               *map(str, controls), str(FIXTURES / 'robot-expected.png')]
    if args.capture:
        path = work / 'private-capture-16000.f32'
        pcm16(args.capture).tofile(path)
        command += [str(path), str(work / 'recovered-robot36.png')]
    subprocess.run(command, check=True)


if __name__ == '__main__':
    main()
