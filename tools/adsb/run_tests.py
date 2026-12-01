#!/usr/bin/env python3
"""Compile the owned ADS-B package + unchanged IQ/packet contracts and run tests.
Use ADSB_JARS to point to a directory of Kotlin 2.1.20 compiler/runtime/test,
JUnit 4.13.2 and compiler dependency jars. No Gradle/Android/signing required.
"""
from pathlib import Path
import os, subprocess, tempfile
ROOT=Path(__file__).resolve().parents[2]
cache=Path(os.environ.get('GRADLE_USER_HOME',Path.home()/'.gradle'))/'caches/modules-2/files-2.1'
def dep(group,name,version):
    choices=list((cache/group/name/version).glob('*/*.jar'))
    if not choices:raise SystemExit(f'Missing {name} {version}; run Gradle or set ADSB_JARS')
    return choices[0]
if 'ADSB_JARS' in os.environ:jars=list(Path(os.environ['ADSB_JARS']).glob('*.jar'))
else:jars=[dep('org.jetbrains.kotlin','kotlin-compiler-embeddable','2.1.20'),dep('org.jetbrains.kotlin','kotlin-stdlib','2.1.20'),dep('org.jetbrains.kotlin','kotlin-script-runtime','2.1.20'),dep('org.jetbrains.kotlin','kotlin-reflect','1.6.10'),dep('org.jetbrains.intellij.deps','trove4j','1.0.20200330'),dep('org.jetbrains','annotations','13.0'),dep('org.jetbrains.kotlinx','kotlinx-coroutines-core-jvm','1.8.0'),dep('org.jetbrains.kotlin','kotlin-test','2.1.20'),dep('org.jetbrains.kotlin','kotlin-test-junit','2.1.20'),dep('junit','junit','4.13.2'),dep('org.hamcrest','hamcrest-core','1.3')]
cp=os.pathsep.join(map(str,jars))
if not any('kotlin-compiler-embeddable' in str(x) for x in jars): raise SystemExit('Set ADSB_JARS or populate the Gradle compiler cache')
main=ROOT/'core/src/main/kotlin/dev/carpathian/sdr/core/decoders'
tests=ROOT/'core/src/test/kotlin/dev/carpathian/sdr/core/decoders/adsb'
sources=[main.parent/'ProcessingRates.kt',main.parent/'IqRatePlan.kt',*sorted((main/'adsb').glob('*.kt')), main/'IqPacketApi.kt',main/'PacketApi.kt',main/'IqTelemetry.kt',*sorted(tests.glob('*.kt')),ROOT/'tools/adsb/AdsbFileHarness.kt',ROOT/'tools/adsb/AdsbBenchmark.kt',ROOT/'tools/adsb/AdsbWorkerBenchmark.kt']
with tempfile.TemporaryDirectory(prefix='zare-adsb-') as out:
 jdk=Path(os.environ['JAVA_HOME'])
 subprocess.run([os.environ.get('CXX','g++'),'-std=c++17','-O3','-ffp-contract=off','-shared','-fPIC',
  '-I'+str(jdk/'include'),'-I'+str(jdk/'include/linux'),str(ROOT/'app/src/main/cpp/adsb_frontend.cpp'),
  '-o',str(Path(out)/'libsdr_adsb.so')],check=True)
 subprocess.run(['java','-cp',cp,'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17','-classpath',cp,'-d',out,*map(str,sources)],check=True)
 run=['java','-Xmx512m','-Djava.library.path='+out,'-cp',out+os.pathsep+cp]
 subprocess.run(run+['org.junit.runner.JUnitCore','dev.carpathian.sdr.core.decoders.adsb.AdsbInterpolationTest','dev.carpathian.sdr.core.decoders.adsb.AdsbTest','dev.carpathian.sdr.core.decoders.adsb.AdsbOptimizationTest','dev.carpathian.sdr.core.decoders.adsb.AdsbFrontendLifecycleTest'],cwd=ROOT/'core',check=True)
 harness=run+['dev.carpathian.sdr.core.decoders.adsb.AdsbFileHarnessKt']
 for stem in ['clean-2000000','clean-2048000','impaired-2048000','stress-2048000']:
  rate=stem.split('-')[-1];path=ROOT/'core/src/test/resources/decoders/adsb'/f'{stem}.cu8'
  ordinary=subprocess.check_output(harness+[str(path),rate,'32768'],stderr=subprocess.DEVNULL)
  alternate=subprocess.check_output(harness+[str(path),rate,'4095'],stderr=subprocess.DEVNULL)
  assert ordinary==alternate,(stem,'odd-byte read mismatch')
  expected=''.join('*'+h+';\n' for h in (ROOT/'core/src/test/resources/decoders/adsb/published.hex').read_text().splitlines()).encode()
  assert ordinary==expected,(stem,'wrong streamed frames')
 path=ROOT/'core/src/test/resources/decoders/adsb/clean-2048000.cu8'
 bad=Path(out)/'truncated.cu8';bad.write_bytes(path.read_bytes()[:-1])
 invalid=subprocess.run(harness+[str(bad),'2048000'],stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)
 assert invalid.returncode!=0 and b'Truncated CU8' in invalid.stderr
 print('PASS: four streamed IQ files, 32768/4095-byte reads identical; odd finite EOF rejected',flush=True)
 if os.environ.get('ADSB_BENCHMARK'):
  subprocess.run(run+['dev.carpathian.sdr.core.decoders.adsb.AdsbBenchmarkKt'],cwd=ROOT,check=True)
 if os.environ.get('ADSB_WORKER_BENCHMARK'):
  subprocess.run(run+['dev.carpathian.sdr.core.decoders.adsb.AdsbWorkerBenchmarkKt'],cwd=ROOT,check=True)
 if os.environ.get('ADSB_HARNESS'):
  import shlex
  subprocess.run(run+['dev.carpathian.sdr.core.decoders.adsb.AdsbFileHarnessKt',*shlex.split(os.environ['ADSB_HARNESS'])],cwd=ROOT,check=True)
