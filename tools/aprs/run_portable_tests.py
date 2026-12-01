#!/usr/bin/env python3
"""Run ONLY owned APRS tests + WavFile, without Android/Gradle/signing.
Requires Java17 and Kotlin2.1.20 compiler/test JARs + JUnit4.13.2/Hamcrest1.3
in the Gradle Maven cache (or KOTLIN_COMPILER_CP + APRS_TEST_CP overrides).
Does not download dependencies. Compile/run in a disposable directory.
"""
from pathlib import Path
import os, subprocess, tempfile
ROOT=Path(__file__).resolve().parents[2]
CACHE=Path(os.environ.get('GRADLE_USER_HOME',Path.home()/'.gradle'))/'caches/modules-2/files-2.1'
def artifact(group,name,version):
    matches=list((CACHE/group/name/version).glob('*/*.jar'))
    if len(matches)!=1: raise SystemExit(f'Need cached {group}:{name}:{version} or explicit classpath overrides')
    return str(matches[0])
def main():
    java=str(Path(os.environ.get('JAVA_HOME','/usr'))/'bin/java')
    if 'KOTLIN_COMPILER_CP' in os.environ: compiler=os.environ['KOTLIN_COMPILER_CP']
    else:
        jars=[]
        for group in ['org.jetbrains.kotlin','org.jetbrains.kotlinx','org.jetbrains.intellij.deps','org.jetbrains']:
            jars.extend(str(p) for p in (CACHE/group).glob('*/*/*/*.jar'))
        compiler=os.pathsep.join(jars)
    cp=os.environ.get('APRS_TEST_CP') or os.pathsep.join([
        artifact('org.jetbrains.kotlin','kotlin-stdlib','2.1.20'),
        artifact('org.jetbrains.kotlin','kotlin-test','2.1.20'),
        artifact('org.jetbrains.kotlin','kotlin-test-junit','2.1.20'),
        artifact('junit','junit','4.13.2'),artifact('org.hamcrest','hamcrest-core','1.3')])
    main=ROOT/'core/src/main/kotlin/dev/carpathian/sdr/core'
    sources=[main/'WavFile.kt',*[main/'decoders'/name for name in ['PacketApi.kt','PacketHost.kt','IqTelemetry.kt','PcmWork.kt']],
             *sorted((main/'decoders/ax25').glob('*.kt')),*sorted((main/'decoders/aprs').glob('*.kt')),
             *sorted((ROOT/'core/src/test/kotlin/dev/carpathian/sdr/core/decoders/aprs').glob('*.kt'))]
    with tempfile.TemporaryDirectory(prefix='zare-aprs-jvm-') as work:
        subprocess.run([java,'-cp',compiler,'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17','-classpath',cp,'-d',work,*map(str,sources)],cwd=ROOT,check=True)
        subprocess.run([java,'-Xmx512m','-cp',work+os.pathsep+cp,'org.junit.runner.JUnitCore',*['dev.carpathian.sdr.core.decoders.aprs.'+c for c in ['AprsEngineTest','HdlcTest','AprsWorkerTest','AfskRecoveryTest']]],cwd=ROOT/'core',check=True)
if __name__=='__main__': main()
