#!/usr/bin/env python3
"""Portable owned ISM tests. Requires Java17 + Kotlin2.1.20/JUnit4 jars.
ISM_JARS points to a directory of compiler/runtime/test jars, or Maven cache.
No network, Android, signing or Gradle required.
"""
from pathlib import Path
import os,subprocess,tempfile
ROOT=Path(__file__).resolve().parents[2]
cache=Path(os.environ.get('GRADLE_USER_HOME',Path.home()/'.gradle'))/'caches/modules-2/files-2.1'
jars=list(Path(os.environ['ISM_JARS']).glob('*.jar')) if 'ISM_JARS' in os.environ else list(cache.glob('*/*/*/*/*.jar'))
cp=os.pathsep.join(map(str,jars))
main=ROOT/'core/src/main/kotlin/dev/carpathian/sdr/core/decoders'
tests=ROOT/'core/src/test/kotlin/dev/carpathian/sdr/core/decoders/ism'
sources=[*sorted((main/'ism').glob('*.kt')),main/'IqPacketApi.kt',main/'PacketApi.kt',main/'IqTelemetry.kt',main.parent/'ProcessingRates.kt',main.parent/'IqRatePlan.kt',*sorted(tests.glob('*.kt')),*[ROOT/'tools/ism'/name for name in ['IsmBenchmark.kt','IsmFileHarness.kt','IsmCapturePool.kt']]]
with tempfile.TemporaryDirectory(prefix='zare-ism-') as out:
 subprocess.run(['java','-cp',cp,'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17','-classpath',cp,'-d',out,*map(str,sources)],check=True)
 run=['java','-Xmx768m','-cp',out+os.pathsep+cp]
 subprocess.run(run+['org.junit.runner.JUnitCore','dev.carpathian.sdr.core.decoders.ism.IsmTest','dev.carpathian.sdr.core.decoders.ism.IsmFrontendLifecycleTest','dev.carpathian.sdr.core.decoders.ism.IsmRecoveryTest','dev.carpathian.sdr.core.decoders.ism.IsmWeatherExpansionTest','dev.carpathian.sdr.core.decoders.ism.IsmFskTest'],cwd=ROOT/'core',check=True)
 harness=run+['dev.carpathian.sdr.core.decoders.ism.IsmFileHarnessKt']
 for path in sorted((ROOT/'core/src/test/resources/decoders/ism').glob('*.cu8')):
  rate=path.stem.split('-')[-1]
  a=subprocess.check_output(harness+[str(path),rate,'32768'],stderr=subprocess.DEVNULL)
  b=subprocess.check_output(harness+[str(path),rate,'4095'],stderr=subprocess.DEVNULL)
  assert a==b,(path.name,'odd-byte stream mismatch')
 bad=Path(out)/'truncated.cu8';bad.write_bytes(path.read_bytes()[:-1])
 invalid=subprocess.run(harness+[str(bad),rate],stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)
 assert invalid.returncode!=0 and b'Truncated CU8' in invalid.stderr
 print('PASS: eight streamed IQ captures, 32768/4095-byte reads identical; odd finite CU8 count rejected',flush=True)
 if os.environ.get('ISM_BENCHMARK'):
  subprocess.run(run+['dev.carpathian.sdr.core.decoders.ism.IsmBenchmarkKt'],cwd=ROOT,check=True)
 if os.environ.get('ISM_HARNESS'):
  import shlex
  subprocess.run(run+['dev.carpathian.sdr.core.decoders.ism.IsmFileHarnessKt',*shlex.split(os.environ['ISM_HARNESS'])],cwd=ROOT,check=True)
