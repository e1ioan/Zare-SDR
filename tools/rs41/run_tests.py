#!/usr/bin/env python3
"""Portable owned RS41 tests. Requires Java17 + Kotlin2.1.20/JUnit4 jars.
RS41_JARS points to a directory of compiler/runtime/test jars, or Maven cache.
No network, Android, signing or Gradle required.
"""
from pathlib import Path
import os,subprocess,tempfile
ROOT=Path(__file__).resolve().parents[2]
cache=Path(os.environ.get('GRADLE_USER_HOME',Path.home()/'.gradle'))/'caches/modules-2/files-2.1'
jars=list(Path(os.environ['RS41_JARS']).glob('*.jar')) if 'RS41_JARS' in os.environ else list(cache.glob('*/*/*/*/*.jar'))
cp=os.pathsep.join(map(str,jars))
main=ROOT/'core/src/main/kotlin/dev/carpathian/sdr/core/decoders'
tests=ROOT/'core/src/test/kotlin/dev/carpathian/sdr/core/decoders/rs41'
sources=[main.parent/'ProcessingRates.kt',main.parent/'IqRatePlan.kt',*sorted((main/'rs41').glob('*.kt')),main/'IqPacketApi.kt',main/'PacketApi.kt',main/'IqTelemetry.kt',*sorted(tests.glob('*.kt')),*[ROOT/'tools/rs41'/n for n in ['Rs41FileHarness.kt','Rs41Benchmark.kt','Rs41IqEngine0362Reference.kt']]]
with tempfile.TemporaryDirectory(prefix='zare-rs41-') as out:
 subprocess.run(['java','-cp',cp,'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17','-classpath',cp,'-d',out,*map(str,sources)],check=True)
 run=['java','-Xmx768m','-cp',out+os.pathsep+cp]
 subprocess.run(run+['org.junit.runner.JUnitCore','dev.carpathian.sdr.core.decoders.rs41.Rs41Test','dev.carpathian.sdr.core.decoders.rs41.Rs41FrontendLifecycleTest'],cwd=ROOT/'core',check=True)
 harness=run+['dev.carpathian.sdr.core.decoders.rs41.Rs41FileHarnessKt']
 for stem in ['clean-1024000','clean-2048000','impaired-1024000']:
  path=ROOT/'core/src/test/resources/decoders/rs41'/f'{stem}.cu8';rate=stem.split('-')[-1]
  a=subprocess.check_output(harness+['iq',str(path),rate,'32768'],stderr=subprocess.DEVNULL)
  b=subprocess.check_output(harness+['iq',str(path),rate,'4095'],stderr=subprocess.DEVNULL)
  assert a==b and len(a.splitlines())==2,(stem,'streaming mismatch')
 bad=Path(out)/'truncated.cu8';bad.write_bytes(path.read_bytes()[:-1])
 invalid=subprocess.run(harness+['iq',str(bad),rate],stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)
 assert invalid.returncode!=0 and b'Truncated CU8' in invalid.stderr
 print('PASS: three streamed IQ files, 32768/4095-byte reads identical; odd finite CU8 byte count rejected',flush=True)
 if os.environ.get('RS41_BENCHMARK'):
  subprocess.run(run+['dev.carpathian.sdr.core.decoders.rs41.Rs41BenchmarkKt'],cwd=ROOT,check=True)
 if os.environ.get('RS41_HARNESS'):
  import shlex
  subprocess.run(run+['dev.carpathian.sdr.core.decoders.rs41.Rs41FileHarnessKt',*shlex.split(os.environ['RS41_HARNESS'])],cwd=ROOT,check=True)
