#!/usr/bin/env python3
"""Host JNI differential check. JDK17, g++, and populated Gradle compiler cache required."""
from pathlib import Path
import os, subprocess, sys, tempfile
ROOT=Path(__file__).resolve().parents[2]
cache=Path(os.environ.get('GRADLE_USER_HOME',Path.home()/'.gradle'))/'caches/modules-2/files-2.1'
def dep(group,name,version):
    return str(next((cache/group/name/version).glob('*/*.jar')))
jars=[dep(g,n,v) for g,n,v in [
('org.jetbrains.kotlin','kotlin-compiler-embeddable','2.1.20'),('org.jetbrains.kotlin','kotlin-stdlib','2.1.20'),
('org.jetbrains.kotlin','kotlin-script-runtime','2.1.20'),('org.jetbrains.kotlin','kotlin-reflect','1.6.10'),
('org.jetbrains.intellij.deps','trove4j','1.0.20200330'),('org.jetbrains','annotations','13.0'),
('org.jetbrains.kotlinx','kotlinx-coroutines-core-jvm','1.8.0')]]
cp=os.pathsep.join(jars)
jdk=Path(os.environ['JAVA_HOME'])
base=ROOT/'core/src/main/kotlin/dev/carpathian/sdr/core/decoders'
sources=[base.parent/'ProcessingRates.kt',base.parent/'IqRatePlan.kt',*sorted((base/'adsb').glob('*.kt')),*[base/n for n in ['IqPacketApi.kt','PacketApi.kt','IqTelemetry.kt']],ROOT/'tools/adsb/NativeAdsbComparison.kt',ROOT/'tools/adsb/AdsbSynthetic.kt']
with tempfile.TemporaryDirectory(prefix='zare-native-adsb-') as work:
    work=Path(work)
    subprocess.run(['g++','-std=c++17','-O3','-ffp-contract=off','-shared','-fPIC','-I'+str(jdk/'include'),'-I'+str(jdk/'include/linux'),str(ROOT/'app/src/main/cpp/adsb_frontend.cpp'),'-o',str(work/'libsdr_adsb.so')],check=True)
    subprocess.run([str(jdk/'bin/java'),'-cp',cp,'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17','-classpath',cp,'-d',str(work),*map(str,sources)],check=True)
    subprocess.run([str(jdk/'bin/java'),'-Djava.library.path='+str(work),'-cp',str(work)+os.pathsep+cp,'dev.carpathian.sdr.core.decoders.adsb.validation.NativeAdsbComparisonKt',*sys.argv[1:]],cwd=ROOT,check=True)
