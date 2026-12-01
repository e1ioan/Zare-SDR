#!/usr/bin/env python3
"""Host tests for the unified native AIS DSP and owned Kotlin protocol/state.
Build :core:jar first. No Android device, signing, network or runtime fallback.
"""
from pathlib import Path
import os, subprocess, tempfile
ROOT=Path(__file__).resolve().parents[2]
CACHE=Path(os.environ.get('GRADLE_USER_HOME',Path.home()/'.gradle'))/'caches/modules-2/files-2.1'
def artifact(group,name,version):
    return str(next((CACHE/group/name/version).glob('*/*.jar')))
def main():
    jdk=Path(os.environ['JAVA_HOME']);java=str(jdk/'bin/java');core=ROOT/'core/build/libs/core.jar'
    if not core.is_file():raise SystemExit('Build :core:jar first')
    jars=[artifact(g,n,v)for g,n,v in [
      ('org.jetbrains.kotlin','kotlin-compiler-embeddable','2.1.20'),('org.jetbrains.kotlin','kotlin-stdlib','2.1.20'),
      ('org.jetbrains.kotlin','kotlin-script-runtime','2.1.20'),('org.jetbrains.kotlin','kotlin-reflect','1.6.10'),
      ('org.jetbrains.intellij.deps','trove4j','1.0.20200330'),('org.jetbrains','annotations','13.0'),
      ('org.jetbrains.kotlinx','kotlinx-coroutines-core-jvm','1.8.0'),('org.jetbrains.kotlin','kotlin-test','2.1.20'),
      ('org.jetbrains.kotlin','kotlin-test-junit','2.1.20'),('junit','junit','4.13.2'),('org.hamcrest','hamcrest-core','1.3')]]
    cp=os.pathsep.join([str(core),*jars]);tests=ROOT/'core/src/test/kotlin/dev/carpathian/sdr/core/decoders/ais'
    sources=[*sorted(tests.glob('*.kt')),ROOT/'tools/ais/AisFileHarness.kt']
    with tempfile.TemporaryDirectory(prefix='zare-ais-host-')as work:
        subprocess.run([os.environ.get('CXX','g++'),'-std=c++17','-O3','-ffp-contract=off','-shared','-fPIC',
            '-I'+str(jdk/'include'),'-I'+str(jdk/'include/linux'),str(ROOT/'app/src/main/cpp/ais_frontend.cpp'),
            '-o',str(Path(work)/'libsdr_ais.so')],check=True)
        subprocess.run([java,'-Xmx512m','-cp',cp,'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect',
            '-jvm-target','17','-classpath',cp,'-Xfriend-paths='+str(core),'-d',work,*map(str,sources)],check=True)
        run=[java,'-Xmx512m','-Djava.library.path='+work,'-cp',work+os.pathsep+cp]
        classes=['dev.carpathian.sdr.core.decoders.ais.'+p.stem for p in sorted(tests.glob('*Test.kt'))]
        subprocess.run(run+['org.junit.runner.JUnitCore',*classes],cwd=ROOT/'core',check=True)
        harness=run+['dev.carpathian.sdr.core.decoders.ais.AisFileHarnessKt']
        path=ROOT/'core/src/test/resources/decoders/ais/dual-1024000.cu8'
        ordinary=subprocess.check_output(harness+[str(path),'1024000','162000000','32768'])
        odd=subprocess.check_output(harness+[str(path),'1024000','162000000','4095'])
        assert ordinary==odd,'Odd-byte input changed AIS frames or clocks'
        damaged=Path(work)/'odd.cu8';damaged.write_bytes(path.read_bytes()[:-1])
        result=subprocess.run(harness+[str(damaged),'1024000','162000000'],stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)
        assert result.returncode!=0 and b'Truncated CU8'in result.stderr
        print('PASS streamed IQ: regular/odd reads identical; odd finite EOF rejected')
if __name__=='__main__':main()
