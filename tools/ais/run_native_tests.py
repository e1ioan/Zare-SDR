#!/usr/bin/env python3
"""Host JNI differential check. JDK17, g++, and populated Gradle compiler cache required."""
from pathlib import Path
import os, subprocess, tempfile
ROOT=Path(__file__).resolve().parents[2]
cache=Path(os.environ.get('GRADLE_USER_HOME',Path.home()/'.gradle'))/'caches/modules-2/files-2.1'
def dep(group,name,version):
    return str(next((cache/group/name/version).glob('*/*.jar')))
jars=[dep(g,n,v) for g,n,v in [
('org.jetbrains.kotlin','kotlin-compiler-embeddable','2.1.20'),('org.jetbrains.kotlin','kotlin-stdlib','2.1.20'),
('org.jetbrains.kotlin','kotlin-script-runtime','2.1.20'),('org.jetbrains.kotlin','kotlin-reflect','1.6.10'),
('org.jetbrains.intellij.deps','trove4j','1.0.20200330'),('org.jetbrains','annotations','13.0'),
('org.jetbrains.kotlinx','kotlinx-coroutines-core-jvm','1.8.0')]]
core=ROOT/'core/build/libs/core.jar'
if not core.is_file(): raise SystemExit('Build :core:jar first')
cp=os.pathsep.join([str(core),*jars])
jdk=Path(os.environ['JAVA_HOME'])
base=ROOT/'core/src/main/kotlin/dev/carpathian/sdr/core/decoders'
sources=[*sorted((base/'ais').glob('*.kt')),*[base/n for n in ['IqPacketApi.kt','PacketApi.kt','IqTelemetry.kt']],ROOT/'tools/ais/NativeAisComparison.kt']
with tempfile.TemporaryDirectory(prefix='zare-native-ais-') as work:
    work=Path(work)
    subprocess.run(['g++','-std=c++17','-O3','-ffp-contract=off','-shared','-fPIC','-I'+str(jdk/'include'),'-I'+str(jdk/'include/linux'),str(ROOT/'app/src/main/cpp/ais_frontend.cpp'),'-o',str(work/'libsdr_ais.so')],check=True)
    subprocess.run([str(jdk/'bin/java'),'-cp',cp,'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17','-classpath',cp,'-d',str(work),*map(str,sources)],check=True)
    reference=work/'reference'
    reference.mkdir()
    # ABI-only shim for the frozen test oracle; its DSP/decision code is untouched.
    frozen=(ROOT/'tools/ais/reference/ais_frontend_0361.cpp').read_text()
    frozen=frozen.replace('NativeAisFrontend_create(', 'NativeAisFrontend_createV2(')
    frozen=frozen.replace('NativeAisFrontend_processNative(', 'NativeAisFrontend_processNativeV2(')
    frozen=frozen.replace('jintArray counts)', 'jintArray counts,jbyteArray recovered)')
    frozen=frozen.replace('    env->SetIntArrayRegion(counts,0,2,sizes.data());',
        '    env->SetIntArrayRegion(counts,0,2,sizes.data()); jbyte empty[2]{}; env->SetByteArrayRegion(recovered,0,2,empty);')
    (reference/'ais_frontend_reference.cpp').write_text(frozen)
    subprocess.run(['g++','-std=c++17','-O3','-ffp-contract=off','-shared','-fPIC','-I'+str(jdk/'include'),'-I'+str(jdk/'include/linux'),str(reference/'ais_frontend_reference.cpp'),'-o',str(reference/'libsdr_ais.so')],check=True)
    def java(library,*args):
        return subprocess.check_output([str(jdk/'bin/java'),'-Djava.library.path='+str(library),'-cp',str(work)+os.pathsep+cp,'NativeAisComparisonKt',*args],cwd=ROOT,text=True)
    expected=java(reference,'--decisions')
    actual=java(work,'--decisions')
    assert actual==expected, 'Native discriminator decisions or sample offsets changed'
    print(f'PASS exact discriminator levels and clocks against frozen 0.36.1: {len(actual.splitlines())} fixture/center combinations',flush=True)
    print('Frozen 0.36.1 JNI + native DSP (host thread CPU):',flush=True)
    print(java(reference,'--frontend-timing'),end='',flush=True)
    print('Optimized JNI + native DSP (host thread CPU):',flush=True)
    print(java(work,'--frontend-timing'),end='',flush=True)
    print(java(work),end='',flush=True)
